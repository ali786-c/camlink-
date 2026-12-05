using System.IO.MemoryMappedFiles;
using System.Runtime.InteropServices;

namespace CamLink.Windows.Services;

/// <summary>
/// Publishes decoded NV12 frames into the named shared-memory mapping that
/// the virtual-camera media source reads (see CamLink.Shared/FrameRingBuffer.h
/// for the layout contract - this class mirrors it byte for byte).
///
/// Mapping: Global\CamLinkFrameBuffer, 64-byte header + one NV12 slot
/// (max 1920x1080). "Global\" matters: the reader runs in the Frame Server
/// service session, not in this app's session, so a Local\ mapping would be
/// invisible to it. The mapping is created with a security descriptor that
/// grants Everyone read/write; without it the Local Service account cannot
/// open it and the camera shows black. See the P/Invoke below.
///
/// Tearing guard: Sequence is incremented before AND after each write
/// (odd = write in progress). The reader snapshots Sequence, copies the
/// payload, then re-checks; a mismatch means "retry next frame".
/// </summary>
public sealed class FrameHub : IDisposable
{
    public const string MappingName = @"Global\CamLinkFrameBuffer";
    public const string FrameReadyEventName = @"Global\CamLinkFrameReady";

    private const uint Magic = 0x434C4E4B; // 'CLNK'
    private const uint Version = 1;
    private const int HeaderBytes = 64;
    private const int MaxNv12Bytes = 1920 * 1080 * 3 / 2;
    private const int MappingBytes = HeaderBytes + MaxNv12Bytes;

    private MemoryMappedFile? _mmf;
    private MemoryMappedViewAccessor? _accessor;
    private EventWaitHandle? _frameReady;
    private bool _disposed;
    private uint _frameIndex;

    /// <summary>Create (or open, if a previous CamLink run left it) the mapping. Call once at startup.</summary>
    public void Start()
    {
        if (_accessor is not null) return;
        // A permissive DACL is required: Frame Server runs as Local Service.
        var security = new MemoryMappedFileSecurity();
        security.AddAccessRule(new System.Security.AccessControl.AccessRule<MemoryMappedFileRights>(
            new System.Security.Principal.SecurityIdentifier(
                System.Security.Principal.WellKnownSidType.WorldSid, null),
            MemoryMappedFileRights.FullControl,
            System.Security.AccessControl.AccessControlType.Allow));
        _mmf = MemoryMappedFile.CreateOrOpen(MappingName, MappingBytes,
            MemoryMappedFileAccess.ReadWrite, MemoryMappedFileOptions.None, security, HandleInheritability.None);
        _accessor = _mmf.CreateViewAccessor(0, MappingBytes, MemoryMappedFileAccess.ReadWrite);
        _frameReady = new EventWaitHandle(false, EventResetMode.AutoReset, FrameReadyEventName);
        // Initialise the header so a reader that opens the mapping early
        // sees Magic set but WriterPid 0 / FrameIndex 0 = "no frame yet".
        _accessor.Write(0, Magic);
        _accessor.Write(4, Version);
        _accessor.Write(40, 0u);
    }

    /// <summary>Publish one decoded NV12 frame. Safe to call at 30/60fps from the decoder thread.</summary>
    public void Publish(byte[] nv12, int width, int height, long timestamp100ns)
    {
        if (_accessor is null) throw new InvalidOperationException("FrameHub.Start() has not been called.");
        if (width <= 0 || height <= 0 || width > 1920 || height > 1080)
            throw new ArgumentOutOfRangeException(nameof(width));
        int bytes = width * height * 3 / 2;
        if (nv12.Length < bytes)
            throw new ArgumentException($"NV12 buffer is {nv12.Length} bytes, need {bytes} for {width}x{height}.", nameof(nv12));

        _frameIndex++;
        uint seq = _frameIndex * 2 - 1; // odd = writing
        _accessor.Write(36, seq);
        _accessor.Write(8, (uint)width);
        _accessor.Write(12, (uint)height);
        _accessor.Write(16, (uint)width); // stride == width, no padding
        _accessor.Write(20, _frameIndex);
        _accessor.Write(24, timestamp100ns);
        _accessor.Write(32, (uint)bytes);
        _accessor.Write(40, (uint)Environment.ProcessId);
        _accessor.WriteArray(HeaderBytes, nv12, 0, bytes);
        _accessor.Write(36, seq + 1); // even = complete
        _accessor.Flush();
        _frameReady?.Set();
    }

    // Mirror / flip flags for the VIRTUAL camera feed. Written into header
    // Reserved1 (offset 44): bit 0 = mirror, bit 1 = flip vertical. The
    // native media source reads these per frame and flips the NV12 itself,
    // so the Zoom/Meet feed matches the preview. Preview mirroring is
    // applied separately in PreviewRenderer.
    private bool _mirror;
    private bool _flipVertical;

    public bool Mirror
    {
        get => _mirror;
        set { _mirror = value; WriteTransformFlags(); }
    }

    public bool FlipVertical
    {
        get => _flipVertical;
        set { _flipVertical = value; WriteTransformFlags(); }
    }

    private void WriteTransformFlags()
    {
        if (_accessor is null) return;
        uint flags = (_mirror ? 1u : 0u) | (_flipVertical ? 2u : 0u);
        _accessor.Write(44, flags);
    }

    /// <summary>Mark "no writer" so the media source renders black instead of a stale frame.</summary>
    public void StopPublishing()
    {
        _accessor?.Write(40, 0u);
        _accessor?.Flush();
    }

    public void Dispose()
    {
        if (_disposed) return;
        _disposed = true;
        try { StopPublishing(); } catch { /* mapping already gone */ }
        _accessor?.Dispose();
        _mmf?.Dispose();
        _frameReady?.Dispose();
    }
}
