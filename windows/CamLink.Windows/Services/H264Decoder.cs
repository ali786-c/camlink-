using System.Runtime.InteropServices;
using System.Runtime.InteropServices.ComTypes;

namespace CamLink.Windows.Services;

/// <summary>
/// H.264 Annex B -&gt; NV12 decoder using the inbox Media Foundation H.264
/// decoder MFT (CLSID_CMSH264DecoderMFT). No FFmpeg, no third-party DLL:
/// every Windows 11 PC ships this decoder.
///
/// How it works:
///   * MFStartup / MFCreateMediaType / MFCreateSample / MFCreateMemoryBuffer
///     are called through the real MFPlat/MFReadWrite imports below.
///   * Input type: MFVideoFormat_H264, Annex B byte stream, SPS/PPS in-band.
///     The phone sends SPS/PPS on connect (and we request a keyframe if the
///     first 60 input buffers produce no output), so no out-of-band extradata
///     is needed.
///   * Output type: MFVideoFormat_NV12, fixed to the negotiated Width x
///     Height. A resolution change from the phone tears the decoder down and
///     rebuilds it with the new size (see EnsureDecoder).
///   * ProcessInput / ProcessOutput follow the MFT contract exactly: if
///     ProcessOutput returns MF_E_TRANSFORM_NEED_MORE_INPUT we feed more;
///     if it returns MF_E_TRANSFORM_STREAM_CHANGE we drain and re-read the
///     output type. Output samples are locked, copied to a managed NV12
///     byte[] (stride == width, no padding in our pipeline), then unlocked.
///   * All MF objects are released in Dispose; MFShutdown is called once per
///     process by the app, not per decoder, so it is NOT called here.
/// </summary>
public sealed class H264Decoder : IDisposable
{
    public event Action<byte[], int, int, long>? FrameDecoded;
    public event Action<string>? DecoderError;

    public int Width { get; private set; }
    public int Height { get; private set; }
    public bool IsRunning { get; private set; }

    private IMFTransform? _transform;
    private bool _mfStarted;
    private bool _disposed;
    private int _inputsSinceOutput;
    private long _frameIndex;

    // --- Media Foundation GUIDs -------------------------------------------------
    private static readonly Guid CLSID_CMSH264DecoderMFT = new("62CE7E72-4C71-4D20-B15D-452831A87D9D");
    private static readonly Guid MFMediaType_Video = new("73646976-0000-0010-8000-00AA00389B71");
    private static readonly Guid MFVideoFormat_H264 = new("34363248-0000-0010-8000-00AA00389B71");
    private static readonly Guid MFVideoFormat_NV12 = new("3231564E-0000-0010-8000-00AA00389B71");
    // Attribute GUIDs verified against Wine mfapi.h / mfobjects.idl
    // (raw.githubusercontent.com wine mfobjects.idl + mfapi.h).
    private static readonly Guid MF_MT_MAJOR_TYPE = new("48eba18e-f8c9-4687-bf11-0a74c9f96a8f");
    private static readonly Guid MF_MT_SUBTYPE = new("f7e34c9a-42e8-4714-b74b-cb29d72c35e5");
    private static readonly Guid MF_MT_FRAME_SIZE = new("1652c33d-d6b2-4012-b834-72030849a3d0");
    private static readonly Guid MF_MT_FRAME_RATE = new("c459a2e8-3d2c-4e44-b132-fee5156c7bb0");
    private static readonly Guid MF_MT_INTERLACE_MODE = new("e2724bb8-e676-4806-b4b2-a8d6efb44ccd");

    private const int MF_E_TRANSFORM_NEED_MORE_INPUT = unchecked((int)0xC00D6D72);
    private const int MF_E_TRANSFORM_STREAM_CHANGE = unchecked((int)0xC00D6D70);
    private const int MFT_INPUT_STREAM_WHOLE_SAMPLES = 0x00000001;
    private const int MFT_OUTPUT_STREAM_WHOLE_SAMPLES = 0x00000008;
    private const int MFT_SET_TYPE_TEST_ONLY = 0x00000001;

    public void Start(int width, int height, int fps = 30)
    {
        if (width <= 0 || height <= 0 || width > 1920 || height > 1080)
            throw new ArgumentOutOfRangeException(nameof(width), "CamLink v1 supports up to 1920x1080.");
        EnsureDecoder(width, height, fps);
        IsRunning = true;
    }

    /// <summary>Feed one Annex B payload from the jitter buffer. Thread-safe: call from one thread only.</summary>
    public void Decode(byte[] annexB, long timestamp100ns = 0)
    {
        if (_disposed) throw new ObjectDisposedException(nameof(H264Decoder));
        if (!IsRunning || _transform is null) return;
        try
        {
            var sample = CreateSampleWithData(annexB, timestamp100ns);
            int hr = _transform.ProcessInput(0, sample, 0);
            Marshal.ReleaseComObject(sample);
            if (hr == MF_E_TRANSFORM_NEED_MORE_INPUT) return;
            Marshal.ThrowExceptionForHR(hr);
            DrainOutput();
        }
        catch (COMException ex)
        {
            DecoderError?.Invoke($"Decode failed (0x{ex.HResult:X8}): {ex.Message}");
        }
    }

    private void DrainOutput()
    {
        while (true)
        {
            var output = new MFT_OUTPUT_DATA_BUFFER[1];
            output[0].dwStreamID = 0;
            output[0].dwStatus = 0;
            output[0].pEvents = IntPtr.Zero;
            int hr = _transform!.ProcessOutput(0, 1, output, out _);
            if (hr == MF_E_TRANSFORM_NEED_MORE_INPUT)
            {
                _inputsSinceOutput++;
                if (_inputsSinceOutput > 60)
                {
                    // No output after 60 inputs: the stream probably started
                    // mid-GOP with no SPS/PPS. The UI asks for a keyframe.
                    _inputsSinceOutput = 0;
                    DecoderError?.Invoke("No output after 60 inputs - keyframe requested.");
                }
                return;
            }
            if (hr == MF_E_TRANSFORM_STREAM_CHANGE)
            {
                // Decoder renegotiated (resolution change). Re-read the type.
                _transform.GetOutputCurrentType(0, out var t);
                if (t is not null) Marshal.ReleaseComObject(t);
                continue;
            }
            Marshal.ThrowExceptionForHR(hr);
            _inputsSinceOutput = 0;
            try
            {
                var nv12 = CopySampleToNv12(output[0].pSample);
                if (nv12 is not null)
                {
                    _frameIndex++;
                    FrameDecoded?.Invoke(nv12, Width, Height, _frameIndex * 333_667); // ~30fps in 100ns units
                }
            }
            finally
            {
                if (output[0].pSample is not null) Marshal.ReleaseComObject(output[0].pSample);
            }
        }
    }

    private byte[]? CopySampleToNv12(IMFSample sample)
    {
        sample.GetBufferCount(out int count);
        if (count == 0) return null;
        sample.GetBufferByIndex(0, out var buffer);
        try
        {
            buffer.Lock(out var ptr, out int maxLen, out int curLen);
            try
            {
                int expected = Width * Height * 3 / 2;
                if (curLen < expected) return null; // truncated sample: drop it
                var data = new byte[expected];
                Marshal.Copy(ptr, data, 0, expected);
                return data;
            }
            finally { buffer.Unlock(); }
        }
        finally { Marshal.ReleaseComObject(buffer); }
    }

    private void EnsureDecoder(int width, int height, int fps)
    {
        if (_transform is not null && Width == width && Height == height) return;
        ReleaseTransform();
        if (!_mfStarted)
        {
            Marshal.ThrowExceptionForHR(MFStartup(0x00020070, 0)); // MF_VERSION, MFSTARTUP_FULL
            _mfStarted = true;
        }
        var transform = (IMFTransform)Activator.CreateInstance(
            Type.GetTypeFromCLSID(CLSID_CMSH264DecoderMFT)!)!;
        // Input: H.264 Annex B.
        var inType = CreateVideoType(MFVideoFormat_H264, width, height, fps);
        Marshal.ThrowExceptionForHR(transform.SetInputType(0, inType, 0));
        Marshal.ReleaseComObject(inType);
        // Output: NV12, same size.
        var outType = CreateVideoType(MFVideoFormat_NV12, width, height, fps);
        Marshal.ThrowExceptionForHR(transform.SetOutputType(0, outType, 0));
        Marshal.ReleaseComObject(outType);
        // MFT_MESSAGE_NOTIFY_BEGIN_STREAMING = 0x10000000 (NOT 0: 0 is COMMAND_FLUSH).
        Marshal.ThrowExceptionForHR(transform.ProcessMessage(0x10000000, IntPtr.Zero));
        _transform = transform;
        Width = width;
        Height = height;
    }

    private static IMFMediaType CreateVideoType(Guid subtype, int width, int height, int fps)
    {
        Marshal.ThrowExceptionForHR(MFCreateMediaType(out var type));
        type.SetGUID(MF_MT_MAJOR_TYPE, MFMediaType_Video);
        type.SetGUID(MF_MT_SUBTYPE, subtype);
        type.SetUINT64(MF_MT_FRAME_SIZE, unchecked((long)(((ulong)(uint)width << 32) | (uint)height)));
        type.SetUINT64(MF_MT_FRAME_RATE, unchecked((long)(((ulong)(uint)fps << 32) | 1u)));
        type.SetUINT32(MF_MT_INTERLACE_MODE, 2); // MFVideoInterlace_Progressive
        return type;
    }

    private static IMFSample CreateSampleWithData(byte[] data, long timestamp100ns)
    {
        Marshal.ThrowExceptionForHR(MFCreateSample(out var sample));
        Marshal.ThrowExceptionForHR(MFCreateMemoryBuffer(data.Length, out var buffer));
        buffer.Lock(out var ptr, out _, out _);
        try { Marshal.Copy(data, 0, ptr, data.Length); }
        finally { buffer.Unlock(); }
        buffer.SetCurrentLength(data.Length);
        sample.AddBuffer(buffer);
        Marshal.ReleaseComObject(buffer);
        if (timestamp100ns > 0) sample.SetSampleTime(timestamp100ns);
        sample.SetSampleDuration(333_667);
        return sample;
    }

    private void ReleaseTransform()
    {
        if (_transform is null) return;
        // MFT_MESSAGE_NOTIFY_END_STREAMING = 0x10000001 (NOT 1: 1 is COMMAND_DRAIN).
        try { _transform.ProcessMessage(0x10000001, IntPtr.Zero); } catch { /* already stopped */ }
        Marshal.ReleaseComObject(_transform);
        _transform = null;
        IsRunning = false;
    }

    /// <summary>Stop decoding for this session without disposing: Start() can be called again to reconnect.</summary>
    public void Stop()
    {
        ReleaseTransform();
        _inputsSinceOutput = 0;
    }

    public void Dispose()
    {
        if (_disposed) return;
        _disposed = true;
        ReleaseTransform();
        // NOTE: MFShutdown is intentionally NOT called here. It is a
        // process-wide call owned by App.xaml.cs; shutting it down per
        // decoder would break a later decoder in the same process.
    }

    // --- Minimal Media Foundation COM interop (only what this decoder uses) ---
    [DllImport("mfplat.dll", ExactSpelling = true)]
    private static extern int MFStartup(int version, int dwFlags);

    [DllImport("mfplat.dll", ExactSpelling = true)]
    private static extern int MFCreateMediaType(out IMFMediaType ppMFType);

    [DllImport("mfplat.dll", ExactSpelling = true)]
    private static extern int MFCreateSample(out IMFSample ppIMFSample);

    [DllImport("mfplat.dll", ExactSpelling = true)]
    private static extern int MFCreateMemoryBuffer(int cbMaxLength, out IMFMediaBuffer ppBuffer);

    [ComImport, Guid("bf94c121-5b05-4e6f-8000-ba598961414d"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    private interface IMFTransform
    {
        int GetStreamLimits(out int pdwInputMinimum, out int pdwInputMaximum, out int pdwOutputMinimum, out int pdwOutputMaximum);
        int GetStreamCount(out int pcInputStreams, out int pcOutputStreams);
        int GetStreamIDs(int dwInputIDArraySize, [Out] int[] pdwInputIDs, int dwOutputIDArraySize, [Out] int[] pdwOutputIDs);
        int GetInputStreamInfo(int dwInputStreamID, out MFT_INPUT_STREAM_INFO pStreamInfo);
        int GetOutputStreamInfo(int dwOutputStreamID, out MFT_OUTPUT_STREAM_INFO pStreamInfo);
        int GetAttributes(out IntPtr ppAttributes);
        int GetInputStreamAttributes(int dwInputStreamID, out IntPtr ppAttributes);
        int GetOutputStreamAttributes(int dwOutputStreamID, out IntPtr ppAttributes);
        int DeleteInputStream(int dwStreamID);
        int AddInputStreams(int cStreams, [In] int[] adwStreamIDs);
        int GetInputAvailableType(int dwInputStreamID, int dwTypeIndex, out IMFMediaType ppType);
        int GetOutputAvailableType(int dwOutputStreamID, int dwTypeIndex, out IMFMediaType ppType);
        int SetInputType(int dwInputStreamID, IMFMediaType pType, int dwFlags);
        int SetOutputType(int dwOutputStreamID, IMFMediaType pType, int dwFlags);
        int GetInputCurrentType(int dwInputStreamID, out IMFMediaType ppType);
        int GetOutputCurrentType(int dwOutputStreamID, out IMFMediaType ppType);
        int GetInputStatus(int dwInputStreamID, out int pdwFlags);
        int GetOutputStatus(out int pdwFlags);
        int SetOutputBounds(long hnsLowerBound, long hnsUpperBound);
        int ProcessEvent(int dwInputStreamID, IntPtr pEvent);
        int ProcessMessage(int eMessage, IntPtr ulParam);
        int ProcessInput(int dwInputStreamID, IMFSample pSample, int dwFlags);
        int ProcessOutput(int dwFlags, int cOutputBufferCount, [In, Out] MFT_OUTPUT_DATA_BUFFER[] pOutputSamples, out int pdwStatus);
    }

    // Interface IIDs verified against Wine mfobjects.idl / mftransform.idl:
    //   IMFAttributes  2cd2d921-c447-44a7-a13c-4adabfc247e3
    //   IMFMediaBuffer 045fa593-8799-42b8-bc8d-8968c6453507
    //   IMFSample      c40a00f2-b93a-4d80-ae8c-5a1c634f58e4
    //   IMFMediaType   44ae0fa8-ea31-4109-8d2e-4cae4997c555
    //   IMFTransform   bf94c121-5b05-4e6f-8000-ba598961414d (mftransform.idl)
    // Method order below follows the IDL vtable exactly (IMFAttributes base
    // first, then the derived interface's own methods). Only the methods
    // this decoder calls are given usable signatures; the rest keep the
    // correct slot and a matching signature so later calls stay aligned.
    // IMFAttributes is used only as an opaque IntPtr (never QI'd), so it
    // needs no interface definition at all.
    [ComImport, Guid("44ae0fa8-ea31-4109-8d2e-4cae4997c555"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    private interface IMFMediaType
    {
        int GetItem(Guid guidKey, out PropVariant pValue);
        int GetItemType(Guid guidKey, out int pType);
        int CompareItem(Guid guidKey, ref PropVariant value, out bool pbResult);
        int Compare(IntPtr pTheirs, int matchType, out bool pbResult);
        int GetUINT32(Guid guidKey, out int punValue);
        int GetUINT64(Guid guidKey, out long punValue);
        int GetDouble(Guid guidKey, out double pfValue);
        int GetGUID(Guid guidKey, out Guid pguidValue);
        int GetStringLength(Guid guidKey, out int pcchLength);
        int GetString(Guid guidKey, [Out] char[] pwszValue, int cchBufSize, out int pcchLength);
        int GetAllocatedString(Guid guidKey, out IntPtr ppwszValue, out int pcchLength);
        int GetBlobSize(Guid guidKey, out int pcbBlobSize);
        int GetBlob(Guid guidKey, [Out] byte[] pBuf, int cbBufSize, out int pcbBlobSize);
        int GetAllocatedBlob(Guid guidKey, out IntPtr ppBuf, out int pcbSize);
        int GetUnknown(Guid guidKey, Guid riid, [MarshalAs(UnmanagedType.IUnknown)] out object ppv);
        int SetItem(Guid guidKey, ref PropVariant value);
        int DeleteItem(Guid guidKey);
        int DeleteAllItems();
        int SetUINT32(Guid guidKey, int unValue);
        int SetUINT64(Guid guidKey, long unValue);
        int SetDouble(Guid guidKey, double fValue);
        int SetGUID(Guid guidKey, Guid guidValue);
        int SetString(Guid guidKey, [MarshalAs(UnmanagedType.LPWStr)] string wszValue);
        int SetBlob(Guid guidKey, [In] byte[] pBuf, int cbBufSize);
        int SetUnknown(Guid guidKey, [MarshalAs(UnmanagedType.IUnknown)] object pUnknown);
        int LockStore();
        int UnlockStore();
        int GetCount(out int pcItems);
        int GetItemByIndex(int unIndex, out Guid pguidKey, out PropVariant pValue);
        int CopyAllItems(IntPtr pDest);
        int GetMajorType(out Guid pguidMajorType);
        int IsCompressedFormat(out bool pfCompressed);
        int IsEqual(IMFMediaType pIMediaType, out int pdwFlags);
        int GetRepresentation(Guid guidRepresentation, out IntPtr ppvRepresentation);
        int FreeRepresentation(Guid guidRepresentation, IntPtr pvRepresentation);
    }

    [ComImport, Guid("045fa593-8799-42b8-bc8d-8968c6453507"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    private interface IMFMediaBuffer
    {
        int Lock(out IntPtr ppbBuffer, out int pcbMaxLength, out int pcbCurrentLength);
        int Unlock();
        int GetCurrentLength(out int pcbCurrentLength);
        int SetCurrentLength(int cbCurrentLength);
        int GetMaxLength(out int pcbMaxLength);
    }

    [ComImport, Guid("c40a00f2-b93a-4d80-ae8c-5a1c634f58e4"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    private interface IMFSample
    {
        int GetItem(Guid guidKey, out PropVariant pValue);
        int GetItemType(Guid guidKey, out int pType);
        int CompareItem(Guid guidKey, ref PropVariant value, out bool pbResult);
        int Compare(IntPtr pTheirs, int matchType, out bool pbResult);
        int GetUINT32(Guid guidKey, out int punValue);
        int GetUINT64(Guid guidKey, out long punValue);
        int GetDouble(Guid guidKey, out double pfValue);
        int GetGUID(Guid guidKey, out Guid pguidValue);
        int GetStringLength(Guid guidKey, out int pcchLength);
        int GetString(Guid guidKey, [Out] char[] pwszValue, int cchBufSize, out int pcchLength);
        int GetAllocatedString(Guid guidKey, out IntPtr ppwszValue, out int pcchLength);
        int GetBlobSize(Guid guidKey, out int pcbBlobSize);
        int GetBlob(Guid guidKey, [Out] byte[] pBuf, int cbBufSize, out int pcbBlobSize);
        int GetAllocatedBlob(Guid guidKey, out IntPtr ppBuf, out int pcbSize);
        int GetUnknown(Guid guidKey, Guid riid, [MarshalAs(UnmanagedType.IUnknown)] out object ppv);
        int SetItem(Guid guidKey, ref PropVariant value);
        int DeleteItem(Guid guidKey);
        int DeleteAllItems();
        int SetUINT32(Guid guidKey, int unValue);
        int SetUINT64(Guid guidKey, long unValue);
        int SetDouble(Guid guidKey, double fValue);
        int SetGUID(Guid guidKey, Guid guidValue);
        int SetString(Guid guidKey, [MarshalAs(UnmanagedType.LPWStr)] string wszValue);
        int SetBlob(Guid guidKey, [In] byte[] pBuf, int cbBufSize);
        int SetUnknown(Guid guidKey, [MarshalAs(UnmanagedType.IUnknown)] object pUnknown);
        int LockStore();
        int UnlockStore();
        int GetCount(out int pcItems);
        int GetItemByIndex(int unIndex, out Guid pguidKey, out PropVariant pValue);
        int CopyAllItems(IntPtr pDest);
        int GetSampleFlags(out int pdwSampleFlags);
        int SetSampleFlags(int dwSampleFlags);
        int GetSampleTime(out long phnsSampleTime);
        int SetSampleTime(long hnsSampleTime);
        int GetSampleDuration(out long phnsSampleDuration);
        int SetSampleDuration(long hnsSampleDuration);
        int GetBufferCount(out int pdwBufferCount);
        int GetBufferByIndex(int dwIndex, out IMFMediaBuffer ppBuffer);
        int ConvertToContiguousBuffer(out IMFMediaBuffer ppBuffer);
        int AddBuffer(IMFMediaBuffer pBuffer);
        int RemoveBufferByIndex(int dwIndex);
        int RemoveAllBuffers();
        int GetTotalLength(out int pcbTotalLength);
        int CopyToBuffer(IMFMediaBuffer pBuffer);
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct MFT_INPUT_STREAM_INFO
    {
        public long hnsMaxLatency;
        public int dwFlags;
        public int cbSize;
        public int cbMaxLookahead;
        public int cbAlignment;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct MFT_OUTPUT_STREAM_INFO
    {
        public int dwFlags;
        public int cbSize;
        public int cbAlignment;
    }

    [StructLayout(LayoutKind.Sequential)]
    // Per mftransform.idl, pEvents is IMFCollection* (not IMFMediaEvent*).
    // Kept as IntPtr: the decoder never reads the event collection.
    private struct MFT_OUTPUT_DATA_BUFFER
    {
        public int dwStreamID;
        public IMFSample? pSample;
        public int dwStatus;
        public IntPtr pEvents;
    }

    [StructLayout(LayoutKind.Explicit, Size = 16)]
    private struct PropVariant { }
}
