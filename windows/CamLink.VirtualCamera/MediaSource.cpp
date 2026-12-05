// CamLink.VirtualCamera / MediaSource.cpp
// Implementation of the custom IMFMediaSource behind "CamLink Camera".
// See MediaSource.h for the activation flow and interface map.
//
// Sample delivery (verified against Microsoft Docs, IMFMediaStream::
// RequestSample): RequestSample AddRefs the token and queues it FIFO.
// When a frame is ready, the worker pulls the first token, attaches it to
// the sample with the MFSampleExtension_Token attribute, queues an
// MEMediaSample event whose data is the IMFSample, then Releases the token.
// If the source is stopped, RequestSample returns MF_E_MEDIA_SOURCE_WRONGSTATE.
#include "MediaSource.h"
#include <mfapi.h>
#include <mferror.h>
#include <algorithm>
#include <cstring>

namespace CamLink
{
    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------
    static void ApplyMirrorFlip(uint8_t* nv12, uint32_t width, uint32_t height, bool mirror, bool flip)
    {
        if (!mirror && !flip) return;
        uint32_t ySize = width * height;
        // Horizontal mirror: reverse each row in place (Y plane, then UV rows
        // in 2-byte pairs). Vertical flip: swap rows top/bottom.
        auto mirrorRow = [](uint8_t* row, uint32_t count, uint32_t elemBytes)
        {
            for (uint32_t i = 0, j = count - 1; i < j; ++i, --j)
                for (uint32_t b = 0; b < elemBytes; ++b)
                    std::swap(row[i * elemBytes + b], row[j * elemBytes + b]);
        };
        if (mirror)
        {
            for (uint32_t y = 0; y < height; ++y) mirrorRow(nv12 + y * width, width, 1);
            for (uint32_t y = 0; y < height / 2; ++y) mirrorRow(nv12 + ySize + y * width, width / 2, 2);
        }
        if (flip)
        {
            std::vector<uint8_t> tmp(width);
            for (uint32_t y = 0, j = height - 1; y < j; ++y, --j)
            {
                std::memcpy(tmp.data(), nv12 + y * width, width);
                std::memcpy(nv12 + y * width, nv12 + j * width, width);
                std::memcpy(nv12 + j * width, tmp.data(), width);
            }
            for (uint32_t y = 0, j = height / 2 - 1; y < j; ++y, --j)
            {
                std::memcpy(tmp.data(), nv12 + ySize + y * width, width);
                std::memcpy(nv12 + ySize + y * width, nv12 + ySize + j * width, width);
                std::memcpy(nv12 + ySize + j * width, tmp.data(), width);
            }
        }
    }

    static void Nv12ToRgb32(const uint8_t* nv12, uint32_t width, uint32_t height, uint8_t* rgb32)
    {
        // BT.601 limited range, same math as PreviewRenderer.cs.
        uint32_t ySize = width * height;
        for (uint32_t y = 0; y < height; ++y)
        {
            for (uint32_t x = 0; x < width; ++x)
            {
                int yVal = nv12[y * width + x];
                int uv = ySize + (y / 2) * width + (x & ~1u);
                int u = (int)nv12[uv] - 128;
                int v = (int)nv12[uv + 1] - 128;
                int c = (yVal - 16) * 1192;
                int r = (c + 1634 * v) >> 10;
                int g = (c - 833 * v - 400 * u) >> 10;
                int b = (c + 2066 * u) >> 10;
                uint8_t* dst = rgb32 + (y * width + x) * 4;
                dst[0] = (uint8_t)std::clamp(b, 0, 255);
                dst[1] = (uint8_t)std::clamp(g, 0, 255);
                dst[2] = (uint8_t)std::clamp(r, 0, 255);
                dst[3] = 255;
            }
        }
    }

    HRESULT CreateCamLinkMediaType(UINT32 width, UINT32 height, UINT32 fpsNum, UINT32 fpsDen, const GUID& subtype, IMFMediaType** out)
    {
        IMFMediaType* type = nullptr;
        HRESULT hr = MFCreateMediaType(&type);
        if (FAILED(hr)) return hr;
        hr = type->SetGUID(MF_MT_MAJOR_TYPE, MFMediaType_Video);
        if (SUCCEEDED(hr)) hr = type->SetGUID(MF_MT_SUBTYPE, subtype);
        if (SUCCEEDED(hr)) hr = MFSetAttributeSize(type, MF_MT_FRAME_SIZE, width, height);
        if (SUCCEEDED(hr)) hr = MFSetAttributeRatio(type, MF_MT_FRAME_RATE, fpsNum, fpsDen);
        if (SUCCEEDED(hr)) hr = type->SetUINT32(MF_MT_INTERLACE_MODE, MFVideoInterlace_Progressive);
        if (SUCCEEDED(hr)) hr = type->SetUINT32(MF_MT_ALL_SAMPLES_INDEPENDENT, TRUE);
        if (FAILED(hr)) { type->Release(); return hr; }
        *out = type;
        return S_OK;
    }

    static HRESULT CreateSampleFromBytes(const uint8_t* data, uint32_t bytes, LONGLONG time100ns, LONGLONG duration100ns, IMFSample** out)
    {
        IMFMediaBuffer* buffer = nullptr;
        HRESULT hr = MFCreateMemoryBuffer(bytes, &buffer);
        if (FAILED(hr)) return hr;
        BYTE* ptr = nullptr;
        DWORD maxLen = 0, curLen = 0;
        hr = buffer->Lock(&ptr, &maxLen, &curLen);
        if (SUCCEEDED(hr))
        {
            std::memcpy(ptr, data, bytes);
            buffer->Unlock();
            buffer->SetCurrentLength(bytes);
        }
        IMFSample* sample = nullptr;
        if (SUCCEEDED(hr)) hr = MFCreateSample(&sample);
        if (SUCCEEDED(hr)) hr = sample->AddBuffer(buffer);
        if (SUCCEEDED(hr)) hr = sample->SetSampleTime(time100ns);
        if (SUCCEEDED(hr)) hr = sample->SetSampleDuration(duration100ns);
        buffer->Release();
        if (FAILED(hr)) { if (sample) sample->Release(); return hr; }
        *out = sample;
        return S_OK;
    }

    // ------------------------------------------------------------------
    // CamLinkMediaSourceActivate
    // ------------------------------------------------------------------
    CamLinkMediaSourceActivate::CamLinkMediaSourceActivate()
    {
        MFCreateAttributes(&m_attributes, 4);
    }

    CamLinkMediaSourceActivate::~CamLinkMediaSourceActivate()
    {
        if (m_attributes) m_attributes->Release();
    }

    ULONG CamLinkMediaSourceActivate::AddRef() { return AddRefImpl(); }
    ULONG CamLinkMediaSourceActivate::Release() { return ReleaseImpl(); }

    HRESULT CamLinkMediaSourceActivate::QueryInterface(REFIID riid, void** ppv)
    {
        if (!ppv) return E_POINTER;
        if (riid == IID_IUnknown || riid == __uuidof(IMFActivate) || riid == __uuidof(IMFAttributes))
        {
            *ppv = static_cast<IMFActivate*>(this);
            AddRef();
            return S_OK;
        }
        *ppv = nullptr;
        return E_NOINTERFACE;
    }

    HRESULT CamLinkMediaSourceActivate::ActivateObject(REFIID riid, void** ppv)
    {
        if (!ppv) return E_POINTER;
        auto* source = new (std::nothrow) CamLinkMediaSource();
        if (!source) return E_OUTOFMEMORY;
        HRESULT hr = source->QueryInterface(riid, ppv);
        source->Release(); // QueryInterface AddRef'd on success
        return hr;
    }

    // ------------------------------------------------------------------
    // CamLinkMediaSource
    // ------------------------------------------------------------------
    CamLinkMediaSource::CamLinkMediaSource()
    {
        MFCreateEventQueue(&m_eventQueue);
        m_stream = new (std::nothrow) CamLinkMediaStream(this);
    }

    CamLinkMediaSource::~CamLinkMediaSource()
    {
        Shutdown();
        if (m_stream) m_stream->Release();
        if (m_eventQueue) m_eventQueue->Release();
    }

    ULONG CamLinkMediaSource::AddRef() { return AddRefImpl(); }
    ULONG CamLinkMediaSource::Release() { return ReleaseImpl(); }

    HRESULT CamLinkMediaSource::QueryInterface(REFIID riid, void** ppv)
    {
        if (!ppv) return E_POINTER;
        if (riid == IID_IUnknown || riid == __uuidof(IMFMediaSource))
        {
            *ppv = static_cast<IMFMediaSource*>(this);
        }
        else if (riid == __uuidof(IMFMediaEventGenerator))
        {
            *ppv = static_cast<IMFMediaEventGenerator*>(this);
        }
        else { *ppv = nullptr; return E_NOINTERFACE; }
        AddRef();
        return S_OK;
    }

    HRESULT CamLinkMediaSource::BeginGetEvent(IMFAsyncCallback* cb, IUnknown* state)
    {
        if (m_shutdown) return MF_E_SHUTDOWN;
        return m_eventQueue->BeginGetEvent(cb, state);
    }
    HRESULT CamLinkMediaSource::EndGetEvent(IMFAsyncResult* result, IMFMediaEvent** evt)
    {
        if (m_shutdown) return MF_E_SHUTDOWN;
        return m_eventQueue->EndGetEvent(result, evt);
    }
    HRESULT CamLinkMediaSource::GetEvent(DWORD flags, IMFMediaEvent** evt)
    {
        if (m_shutdown) return MF_E_SHUTDOWN;
        return m_eventQueue->GetEvent(flags, evt);
    }
    HRESULT CamLinkMediaSource::QueueEvent(MediaEventType type, REFGUID guid, HRESULT hr, const PROPVARIANT* value)
    {
        if (m_shutdown) return MF_E_SHUTDOWN;
        return m_eventQueue->QueueEventParamVar(type, guid, hr, value);
    }

    HRESULT CamLinkMediaSource::GetCharacteristics(DWORD* characteristics)
    {
        if (!characteristics) return E_POINTER;
        if (m_shutdown) return MF_E_SHUTDOWN;
        *characteristics = MFMEDIASOURCE_CAN_PAUSE; // live source: no seek
        return S_OK;
    }

    HRESULT CamLinkMediaSource::CreatePresentationDescriptor(IMFPresentationDescriptor** ppd)
    {
        if (!ppd) return E_POINTER;
        if (m_shutdown) return MF_E_SHUTDOWN;
        IMFStreamDescriptor* sd = nullptr;
        IMFMediaType* types[4] = {};
        HRESULT hr = CreateCamLinkMediaType(1280, 720, 30, 1, MFVideoFormat_NV12, &types[0]);
        if (SUCCEEDED(hr)) hr = CreateCamLinkMediaType(1920, 1080, 30, 1, MFVideoFormat_NV12, &types[1]);
        if (SUCCEEDED(hr)) hr = CreateCamLinkMediaType(1280, 720, 30, 1, MFVideoFormat_RGB32, &types[2]);
        if (SUCCEEDED(hr)) hr = CreateCamLinkMediaType(1920, 1080, 30, 1, MFVideoFormat_RGB32, &types[3]);
        if (SUCCEEDED(hr)) hr = MFCreateStreamDescriptor(0, 4, types, &sd);
        if (SUCCEEDED(hr))
        {
            // Default current type: 720p NV12 (matches the phone default).
            hr = m_stream->SetCurrentMediaType(types[0]);
            m_stream->SetStreamDescriptor(sd);
        }
        if (SUCCEEDED(hr))
        {
            IMFStreamDescriptor* sds[1] = { sd };
            hr = MFCreatePresentationDescriptor(1, sds, ppd);
            if (SUCCEEDED(hr)) (*ppd)->SelectStream(0);
        }
        for (auto* t : types) if (t) t->Release();
        if (sd) sd->Release();
        return hr;
    }

    HRESULT CamLinkMediaSource::Start(IMFPresentationDescriptor* pd, const GUID* timeFormat, const PROPVARIANT* startPos)
    {
        if (m_shutdown) return MF_E_SHUTDOWN;
        if (!pd) return E_POINTER;
        if (timeFormat && *timeFormat != GUID_NULL) return MF_E_UNSUPPORTED_TIME_FORMAT;
        BOOL selected = FALSE;
        IMFStreamDescriptor* sd = nullptr;
        HRESULT hr = pd->GetStreamDescriptorByIndex(0, &selected, &sd);
        if (FAILED(hr)) return hr;
        if (sd) sd->Release();
        {
            std::lock_guard<std::mutex> lock(m_mutex);
            m_started = true;
            m_stopWorker = false;
            m_startTime100ns = 0;
            m_stream->m_started = true; // RequestSample checks this flag
        }
        if (selected)
        {
            PROPVARIANT var;
            PropVariantInit(&var);
            var.vt = VT_I8;
            var.hVal.QuadPart = 0;
            m_stream->QueueEvent(MEStreamStarted, GUID_NULL, S_OK, &var);
            PropVariantClear(&var);
        }
        QueueEvent(MESourceStarted, GUID_NULL, S_OK, nullptr);
        if (!m_worker.joinable())
            m_worker = std::thread(&CamLinkMediaSource::WorkerLoop, this);
        return S_OK;
    }

    HRESULT CamLinkMediaSource::Stop()
    {
        if (m_shutdown) return MF_E_SHUTDOWN;
        {
            std::lock_guard<std::mutex> lock(m_mutex);
            m_started = false;
            m_stream->m_started = false;
            // Drop pending tokens: the pipeline treats a released token with
            // no MEMediaSample as a dropped request (per RequestSample docs).
            while (!m_pendingTokens.empty()) { m_pendingTokens.front()->Release(); m_pendingTokens.pop(); }
        }
        m_stream->QueueEvent(MEStreamStopped, GUID_NULL, S_OK, nullptr);
        QueueEvent(MESourceStopped, GUID_NULL, S_OK, nullptr);
        return S_OK;
    }

    HRESULT CamLinkMediaSource::Pause()
    {
        if (m_shutdown) return MF_E_SHUTDOWN;
        // Live source: pause = stop delivering, keep the worker alive.
        std::lock_guard<std::mutex> lock(m_mutex);
        m_started = false;
        m_stream->m_started = false;
        QueueEvent(MESourcePaused, GUID_NULL, S_OK, nullptr);
        return S_OK;
    }

    HRESULT CamLinkMediaSource::Shutdown()
    {
        {
            std::lock_guard<std::mutex> lock(m_mutex);
            if (m_shutdown) return S_OK;
            m_shutdown = true;
            m_started = false;
            m_stopWorker = true;
            while (!m_pendingTokens.empty()) { m_pendingTokens.front()->Release(); m_pendingTokens.pop(); }
        }
        if (m_worker.joinable()) m_worker.join();
        if (m_eventQueue) m_eventQueue->Shutdown();
        return S_OK;
    }

    void CamLinkMediaSource::OnRequestSample(IMFMediaStream* /*stream*/, IUnknown* token)
    {
        std::lock_guard<std::mutex> lock(m_mutex);
        if (m_shutdown || !m_started) { if (token) token->Release(); return; }
        if (token) token->AddRef();
        m_pendingTokens.push(token); // nullptr token is allowed; stored as-is
    }

    void CamLinkMediaSource::WorkerLoop()
    {
        SharedMemoryReader reader;
        LONGLONG nextTime100ns = 0;
        const LONGLONG frameDuration = 333667; // 30fps in 100ns units
        while (true)
        {
            // Wait for a new frame (or 5ms timeout so shutdown is noticed
            // promptly). The lock is NOT held while waiting.
            reader.WaitForFrame(5);
            IUnknown* token = nullptr;
            {
                std::lock_guard<std::mutex> lock(m_mutex);
                if (m_stopWorker || m_shutdown) return;
                if (!m_started || m_pendingTokens.empty()) continue;
                token = m_pendingTokens.front();
                m_pendingTokens.pop();
            }
            {
                std::lock_guard<std::mutex> lock(m_mutex);
                if (m_stopWorker || m_shutdown) { if (token) token->Release(); return; }
                // --- FRAME-FEED PATH (the only place frames enter the camera) ---
                SharedFrame frame;
                bool haveFrame = reader.IsOpen() ? reader.TryReadLatest(frame) : false;
                if (!haveFrame && !reader.IsOpen()) reader.Open(); // writer may have started
                if (!haveFrame) haveFrame = reader.TryReadLatest(frame);
                IMFMediaType* type = m_stream->CurrentType();
                GUID subtype = MFVideoFormat_NV12;
                UINT32 w = 1280, h = 720;
                if (type)
                {
                    type->GetGUID(MF_MT_SUBTYPE, &subtype);
                    MFGetAttributeSize(type, MF_MT_FRAME_SIZE, &w, &h);
                }
                IMFSample* sample = nullptr;
                HRESULT hr = S_OK;
                if (haveFrame && frame.Width == w && frame.Height == h)
                {
                    // Exact-size frame: publish as-is (mirror/flip applied in place on a copy).
                    std::vector<uint8_t> nv12 = frame.Nv12; // copy: the shared slot may be overwritten
                    ApplyMirrorFlip(nv12.data(), w, h, frame.Mirror, frame.FlipVertical);
                    if (subtype == MFVideoFormat_RGB32)
                    {
                        std::vector<uint8_t> rgb(w * h * 4);
                        Nv12ToRgb32(nv12.data(), w, h, rgb.data());
                        hr = CreateSampleFromBytes(rgb.data(), (uint32_t)rgb.size(), nextTime100ns, frameDuration, &sample);
                    }
                    else
                    {
                        hr = CreateSampleFromBytes(nv12.data(), (uint32_t)nv12.size(), nextTime100ns, frameDuration, &sample);
                    }
                }
                else
                {
                    // No frame yet, or size mismatch (phone changed resolution):
                    // send a black frame at the negotiated size so the consumer
                    // never stalls. The next RequestSample picks up live video.
                    uint32_t bytes = (subtype == MFVideoFormat_RGB32) ? w * h * 4 : w * h * 3 / 2;
                    std::vector<uint8_t> black(bytes, subtype == MFVideoFormat_RGB32 ? 0 : 16);
                    if (subtype == MFVideoFormat_RGB32)
                    {
                        for (uint32_t i = 0; i < w * h; ++i) black[i * 4 + 3] = 255; // opaque alpha
                    }
                    else
                    {
                        // NV12 black: Y=16, U=V=128.
                        std::fill(black.begin() + w * h, black.end(), 128);
                    }
                    hr = CreateSampleFromBytes(black.data(), bytes, nextTime100ns, frameDuration, &sample);
                }
                if (SUCCEEDED(hr) && sample)
                {
                    if (token) sample->SetUnknown(MFSampleExtension_Token, token);
                    sample->SetUINT32(MFSampleExtension_CleanPoint, TRUE);
                    m_stream->DeliverSample(sample);
                    sample->Release();
                    nextTime100ns += frameDuration;
                }
                if (token) token->Release();
            }
        }
    }

    // ------------------------------------------------------------------
    // CamLinkMediaStream
    // ------------------------------------------------------------------
    CamLinkMediaStream::CamLinkMediaStream(CamLinkMediaSource* source) : m_source(source)
    {
        MFCreateEventQueue(&m_eventQueue);
        // Default current type until CreatePresentationDescriptor sets it.
        CreateCamLinkMediaType(1280, 720, 30, 1, MFVideoFormat_NV12, &m_currentType);
    }

    CamLinkMediaStream::~CamLinkMediaStream()
    {
        if (m_eventQueue) { m_eventQueue->Shutdown(); m_eventQueue->Release(); }
        if (m_descriptor) m_descriptor->Release();
        if (m_currentType) m_currentType->Release();
    }

    ULONG CamLinkMediaStream::AddRef() { return AddRefImpl(); }
    ULONG CamLinkMediaStream::Release() { return ReleaseImpl(); }

    HRESULT CamLinkMediaStream::QueryInterface(REFIID riid, void** ppv)
    {
        if (!ppv) return E_POINTER;
        if (riid == IID_IUnknown || riid == __uuidof(IMFMediaStream))
            *ppv = static_cast<IMFMediaStream*>(this);
        else if (riid == __uuidof(IMFMediaEventGenerator))
            *ppv = static_cast<IMFMediaEventGenerator*>(this);
        else if (riid == __uuidof(IMFMediaTypeHandler))
            *ppv = static_cast<IMFMediaTypeHandler*>(this);
        else { *ppv = nullptr; return E_NOINTERFACE; }
        AddRef();
        return S_OK;
    }

    HRESULT CamLinkMediaStream::BeginGetEvent(IMFAsyncCallback* cb, IUnknown* state)
    {
        return m_eventQueue->BeginGetEvent(cb, state);
    }
    HRESULT CamLinkMediaStream::EndGetEvent(IMFAsyncResult* result, IMFMediaEvent** evt)
    {
        return m_eventQueue->EndGetEvent(result, evt);
    }
    HRESULT CamLinkMediaStream::GetEvent(DWORD flags, IMFMediaEvent** evt)
    {
        return m_eventQueue->GetEvent(flags, evt);
    }
    HRESULT CamLinkMediaStream::QueueEvent(MediaEventType type, REFGUID guid, HRESULT hr, const PROPVARIANT* value)
    {
        return m_eventQueue->QueueEventParamVar(type, guid, hr, value);
    }

    HRESULT CamLinkMediaStream::GetMediaSource(IMFMediaSource** source)
    {
        if (!source) return E_POINTER;
        if (!m_source) return MF_E_SHUTDOWN;
        *source = m_source;
        m_source->AddRef();
        return S_OK;
    }

    HRESULT CamLinkMediaStream::GetStreamDescriptor(IMFStreamDescriptor** descriptor)
    {
        if (!descriptor) return E_POINTER;
        if (!m_descriptor) return MF_E_NOT_INITIALIZED;
        *descriptor = m_descriptor;
        m_descriptor->AddRef();
        return S_OK;
    }

    HRESULT CamLinkMediaStream::RequestSample(IUnknown* token)
    {
        if (!m_source || m_source->IsShutdown()) return MF_E_MEDIA_SOURCE_WRONGSTATE;
        if (!m_started) return MF_E_MEDIA_SOURCE_WRONGSTATE;
        m_source->OnRequestSample(this, token);
        return S_OK;
    }

    HRESULT CamLinkMediaStream::DeliverSample(IMFSample* sample)
    {
        PROPVARIANT var;
        PropVariantInit(&var);
        var.vt = VT_UNKNOWN;
        var.punkVal = sample;
        sample->AddRef(); // PROPVARIANT holds a reference until cleared
        HRESULT hr = m_eventQueue->QueueEventParamVar(MEMediaSample, GUID_NULL, S_OK, &var);
        PropVariantClear(&var);
        return hr;
    }

    HRESULT CamLinkMediaStream::IsMediaTypeSupported(IMFMediaType* type, IMFMediaType** closest)
    {
        if (!type) return E_POINTER;
        if (closest) *closest = nullptr;
        GUID subtype = GUID_NULL;
        type->GetGUID(MF_MT_SUBTYPE, &subtype);
        UINT32 w = 0, h = 0;
        MFGetAttributeSize(type, MF_MT_FRAME_SIZE, &w, &h);
        bool ok = (subtype == MFVideoFormat_NV12 || subtype == MFVideoFormat_RGB32)
            && ((w == 1280 && h == 720) || (w == 1920 && h == 1080));
        return ok ? S_OK : MF_E_INVALIDMEDIATYPE;
    }

    HRESULT CamLinkMediaStream::GetMediaTypeCount(DWORD* count)
    {
        if (!count) return E_POINTER;
        *count = 4;
        return S_OK;
    }

    HRESULT CamLinkMediaStream::GetMediaTypeByIndex(DWORD index, IMFMediaType** type)
    {
        if (!type) return E_POINTER;
        switch (index)
        {
        case 0: return CreateCamLinkMediaType(1280, 720, 30, 1, MFVideoFormat_NV12, type);
        case 1: return CreateCamLinkMediaType(1920, 1080, 30, 1, MFVideoFormat_NV12, type);
        case 2: return CreateCamLinkMediaType(1280, 720, 30, 1, MFVideoFormat_RGB32, type);
        case 3: return CreateCamLinkMediaType(1920, 1080, 30, 1, MFVideoFormat_RGB32, type);
        default: return MF_E_NO_MORE_TYPES;
        }
    }

    HRESULT CamLinkMediaStream::SetCurrentMediaType(IMFMediaType* type)
    {
        if (!type) return E_POINTER;
        HRESULT hr = IsMediaTypeSupported(type, nullptr);
        if (FAILED(hr)) return hr;
        if (m_currentType) m_currentType->Release();
        m_currentType = type;
        m_currentType->AddRef();
        return S_OK;
    }

    HRESULT CamLinkMediaStream::GetCurrentMediaType(IMFMediaType** type)
    {
        if (!type) return E_POINTER;
        if (!m_currentType) return MF_E_NOT_INITIALIZED;
        *type = m_currentType;
        m_currentType->AddRef();
        return S_OK;
    }

    HRESULT CamLinkMediaStream::GetMajorType(GUID* type)
    {
        if (!type) return E_POINTER;
        *type = MFMediaType_Video;
        return S_OK;
    }

    // ------------------------------------------------------------------
    // CamLinkClassFactory
    // ------------------------------------------------------------------
    ULONG CamLinkClassFactory::AddRef() { return AddRefImpl(); }
    ULONG CamLinkClassFactory::Release() { return ReleaseImpl(); }

    HRESULT CamLinkClassFactory::QueryInterface(REFIID riid, void** ppv)
    {
        if (!ppv) return E_POINTER;
        if (riid == IID_IUnknown || riid == __uuidof(IClassFactory))
        {
            *ppv = static_cast<IClassFactory*>(this);
            AddRef();
            return S_OK;
        }
        *ppv = nullptr;
        return E_NOINTERFACE;
    }

    HRESULT CamLinkClassFactory::CreateInstance(IUnknown* outer, REFIID riid, void** ppv)
    {
        if (outer) return CLASS_E_NOAGGREGATION;
        if (!ppv) return E_POINTER;
        if (m_clsid == CLSID_CamLinkActivate)
        {
            auto* obj = new (std::nothrow) CamLinkMediaSourceActivate();
            if (!obj) return E_OUTOFMEMORY;
            HRESULT hr = obj->QueryInterface(riid, ppv);
            obj->Release();
            return hr;
        }
        if (m_clsid == CLSID_CamLinkMediaSource)
        {
            auto* obj = new (std::nothrow) CamLinkMediaSource();
            if (!obj) return E_OUTOFMEMORY;
            HRESULT hr = obj->QueryInterface(riid, ppv);
            obj->Release();
            return hr;
        }
        return CLASS_E_CLASSNOTAVAILABLE;
    }

    HRESULT CamLinkClassFactory::LockServer(BOOL /*lock*/) { return S_OK; }
}
