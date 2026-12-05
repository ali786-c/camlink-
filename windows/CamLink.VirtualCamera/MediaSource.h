// CamLink.VirtualCamera / MediaSource.h
// ---------------------------------------------------------------------------
// The custom IMFMediaSource behind "CamLink Camera".
//
// Activation flow (this is the part most virtual-camera write-ups get wrong):
//   1. MFCreateVirtualCamera(sourceId = CLSID_CamLinkActivate) registers the
//      camera. sourceId is the CLSID of CamLinkMediaSourceActivate, NOT of
//      the source itself.
//   2. When an app (Zoom / Camera app / Chrome) opens the camera, the
//      Windows Frame Server service CoCreates that CLSID as IMFActivate
//      (in-process in Frame Server) and calls ActivateObject(IID_IMFMediaSource).
//   3. ActivateObject creates CamLinkMediaSource, which creates one
//      CamLinkMediaStream. The pipeline then calls
//      CreatePresentationDescriptor -> Start -> RequestSample in a loop.
//   4. Every RequestSample is answered from the newest frame in shared
//      memory (SharedMemoryReader). If CamLink.exe is not running, the
//      source delivers a black NV12 frame at the negotiated frame rate so
//      the camera never hangs the consumer - it shows black, then live
//      video the moment the phone connects.
//
// Interfaces implemented (all raw COM; MF interfaces are not WinRT):
//   CamLinkMediaSourceActivate : IMFActivate (+ IMFAttributes, delegated to
//                                an MF attribute store created in the ctor)
//   CamLinkMediaSource         : IMFMediaSource, IMFMediaEventGenerator,
//                                IMFGetService (returns the source itself
//                                for MF_RATE_CONTROL_SERVICE? No - not
//                                implemented; GetService returns
//                                MF_E_UNSUPPORTED_SERVICE for everything.
//                                Rate control is not needed: the phone is
//                                the clock, we always serve the newest frame.)
//   CamLinkMediaStream         : IMFMediaStream, IMFMediaEventGenerator,
//                                IMFMediaTypeHandler
//   CamLinkClassFactory        : IClassFactory (one per CLSID)
// ---------------------------------------------------------------------------
#pragma once
#include <windows.h>
#include <mfapi.h>
#include <mfidl.h>
#include <mfobjects.h>
#include <atomic>
#include <mutex>
#include <queue>
#include <thread>
#include <vector>
#include "SharedMemoryReader.h"

namespace CamLink
{
    // {34DA4ADD-9520-486F-9F9E-5D48E777B654} - Activate class (sourceId for MFCreateVirtualCamera).
    // {34DA4ADD-9520-486F-9F9E-5D48E777B655} - Media source class (used by tests / direct CoCreate).
    inline constexpr GUID CLSID_CamLinkActivate =
        { 0x34da4add, 0x9520, 0x486f, { 0x9f, 0x9e, 0x5d, 0x48, 0xe7, 0x77, 0xb6, 0x54 } };
    inline constexpr GUID CLSID_CamLinkMediaSource =
        { 0x34da4add, 0x9520, 0x486f, { 0x9f, 0x9e, 0x5d, 0x48, 0xe7, 0x77, 0xb6, 0x55 } };

    class CamLinkMediaSource;

    // Minimal refcount base: thread-safe refcount, no aggregation.
    // NOTE: this deliberately does NOT inherit IUnknown. Every MF
    // interface already derives from IUnknown, so a ComObject that
    // also inherited it would give each class two IUnknown subobjects
    // (ambiguous AddRef/Release, abstract class - C2259/C2385).
    // Instead each concrete class declares its own AddRef/Release/
    // QueryInterface overrides (a most-derived-class override fills
    // every IUnknown vtable slot), and those call AddRefImpl/
    // ReleaseImpl here.
    class ComObject
    {
    public:
        ComObject() = default;
        virtual ~ComObject() = default;
        ULONG AddRefImpl() { return ++m_ref; }
        ULONG ReleaseImpl()
        {
            ULONG ref = --m_ref;
            if (ref == 0) delete this;
            return ref;
        }
    protected:
        std::atomic<ULONG> m_ref{ 1 };
    };

    class CamLinkMediaSourceActivate final : public ComObject, public IMFActivate
    {
    public:
        CamLinkMediaSourceActivate();
        ~CamLinkMediaSourceActivate() override;
        // IUnknown (most-derived override: fills every IUnknown slot)
        ULONG STDMETHODCALLTYPE AddRef() override;
        ULONG STDMETHODCALLTYPE Release() override;
        HRESULT STDMETHODCALLTYPE QueryInterface(REFIID riid, void** ppv) override;
        // IMFAttributes (delegated to m_attributes; the pipeline stores the
        // MF_VIRTUALCAMERA_* attributes here, so they must persist).
        HRESULT STDMETHODCALLTYPE GetItem(REFGUID k, PROPVARIANT* v) override { return m_attributes->GetItem(k, v); }
        HRESULT STDMETHODCALLTYPE GetItemType(REFGUID k, MF_ATTRIBUTE_TYPE* t) override { return m_attributes->GetItemType(k, t); }
        HRESULT STDMETHODCALLTYPE CompareItem(REFGUID k, REFPROPVARIANT v, BOOL* r) override { return m_attributes->CompareItem(k, v, r); }
        HRESULT STDMETHODCALLTYPE Compare(IMFAttributes* o, MF_ATTRIBUTES_MATCH_TYPE t, BOOL* r) override { return m_attributes->Compare(o, t, r); }
        HRESULT STDMETHODCALLTYPE GetUINT32(REFGUID k, UINT32* v) override { return m_attributes->GetUINT32(k, v); }
        HRESULT STDMETHODCALLTYPE GetUINT64(REFGUID k, UINT64* v) override { return m_attributes->GetUINT64(k, v); }
        HRESULT STDMETHODCALLTYPE GetDouble(REFGUID k, double* v) override { return m_attributes->GetDouble(k, v); }
        HRESULT STDMETHODCALLTYPE GetGUID(REFGUID k, GUID* v) override { return m_attributes->GetGUID(k, v); }
        HRESULT STDMETHODCALLTYPE GetStringLength(REFGUID k, UINT32* v) override { return m_attributes->GetStringLength(k, v); }
        HRESULT STDMETHODCALLTYPE GetString(REFGUID k, LPWSTR v, UINT32 s, UINT32* l) override { return m_attributes->GetString(k, v, s, l); }
        HRESULT STDMETHODCALLTYPE GetAllocatedString(REFGUID k, LPWSTR* v, UINT32* l) override { return m_attributes->GetAllocatedString(k, v, l); }
        HRESULT STDMETHODCALLTYPE GetBlobSize(REFGUID k, UINT32* v) override { return m_attributes->GetBlobSize(k, v); }
        HRESULT STDMETHODCALLTYPE GetBlob(REFGUID k, UINT8* v, UINT32 s, UINT32* l) override { return m_attributes->GetBlob(k, v, s, l); }
        HRESULT STDMETHODCALLTYPE GetAllocatedBlob(REFGUID k, UINT8** v, UINT32* l) override { return m_attributes->GetAllocatedBlob(k, v, l); }
        HRESULT STDMETHODCALLTYPE GetUnknown(REFGUID k, REFIID r, void** v) override { return m_attributes->GetUnknown(k, r, v); }
        HRESULT STDMETHODCALLTYPE SetItem(REFGUID k, REFPROPVARIANT v) override { return m_attributes->SetItem(k, v); }
        HRESULT STDMETHODCALLTYPE DeleteItem(REFGUID k) override { return m_attributes->DeleteItem(k); }
        HRESULT STDMETHODCALLTYPE DeleteAllItems() override { return m_attributes->DeleteAllItems(); }
        HRESULT STDMETHODCALLTYPE SetUINT32(REFGUID k, UINT32 v) override { return m_attributes->SetUINT32(k, v); }
        HRESULT STDMETHODCALLTYPE SetUINT64(REFGUID k, UINT64 v) override { return m_attributes->SetUINT64(k, v); }
        HRESULT STDMETHODCALLTYPE SetDouble(REFGUID k, double v) override { return m_attributes->SetDouble(k, v); }
        HRESULT STDMETHODCALLTYPE SetGUID(REFGUID k, REFGUID v) override { return m_attributes->SetGUID(k, v); }
        HRESULT STDMETHODCALLTYPE SetString(REFGUID k, LPCWSTR v) override { return m_attributes->SetString(k, v); }
        HRESULT STDMETHODCALLTYPE SetBlob(REFGUID k, const UINT8* v, UINT32 s) override { return m_attributes->SetBlob(k, v, s); }
        HRESULT STDMETHODCALLTYPE SetUnknown(REFGUID k, IUnknown* v) override { return m_attributes->SetUnknown(k, v); }
        HRESULT STDMETHODCALLTYPE LockStore() override { return m_attributes->LockStore(); }
        HRESULT STDMETHODCALLTYPE UnlockStore() override { return m_attributes->UnlockStore(); }
        HRESULT STDMETHODCALLTYPE GetCount(UINT32* v) override { return m_attributes->GetCount(v); }
        HRESULT STDMETHODCALLTYPE GetItemByIndex(UINT32 i, GUID* k, PROPVARIANT* v) override { return m_attributes->GetItemByIndex(i, k, v); }
        HRESULT STDMETHODCALLTYPE CopyAllItems(IMFAttributes* d) override { return m_attributes->CopyAllItems(d); }
        // IMFActivate
        HRESULT STDMETHODCALLTYPE ActivateObject(REFIID riid, void** ppv) override;
        HRESULT STDMETHODCALLTYPE ShutdownObject() override { return S_OK; }
        HRESULT STDMETHODCALLTYPE DetachObject() override { return S_OK; }
    private:
        IMFAttributes* m_attributes = nullptr; // owned, released in dtor
    };

    class CamLinkMediaStream;

    // NOTE: IMFMediaSource already derives from IMFMediaEventGenerator,
    // so it must NOT be listed again (C2250 duplicate base class).
    class CamLinkMediaSource final : public ComObject, public IMFMediaSource
    {
    public:
        CamLinkMediaSource();
        ~CamLinkMediaSource() override;
        // IUnknown (most-derived override: fills every IUnknown slot)
        ULONG STDMETHODCALLTYPE AddRef() override;
        ULONG STDMETHODCALLTYPE Release() override;
        HRESULT STDMETHODCALLTYPE QueryInterface(REFIID riid, void** ppv) override;
        // IMFMediaEventGenerator
        HRESULT STDMETHODCALLTYPE BeginGetEvent(IMFAsyncCallback* cb, IUnknown* state) override;
        HRESULT STDMETHODCALLTYPE EndGetEvent(IMFAsyncResult* result, IMFMediaEvent** evt) override;
        HRESULT STDMETHODCALLTYPE GetEvent(DWORD flags, IMFMediaEvent** evt) override;
        HRESULT STDMETHODCALLTYPE QueueEvent(MediaEventType type, REFGUID guid, HRESULT hr, const PROPVARIANT* value) override;
        // IMFMediaSource
        HRESULT STDMETHODCALLTYPE GetCharacteristics(DWORD* characteristics) override;
        HRESULT STDMETHODCALLTYPE CreatePresentationDescriptor(IMFPresentationDescriptor** ppd) override;
        HRESULT STDMETHODCALLTYPE Start(IMFPresentationDescriptor* pd, const GUID* timeFormat, const PROPVARIANT* startPos) override;
        HRESULT STDMETHODCALLTYPE Stop() override;
        HRESULT STDMETHODCALLTYPE Pause() override;
        HRESULT STDMETHODCALLTYPE Shutdown() override;
        // Internal: called by the stream when a sample was requested.
        void OnRequestSample(IMFMediaStream* stream, IUnknown* token);
        bool IsShutdown() const { return m_shutdown; }
        CamLinkMediaStream* Stream() const { return m_stream; }
    private:
        void WorkerLoop();
        IMFMediaEventQueue* m_eventQueue = nullptr; // owned
        CamLinkMediaStream* m_stream = nullptr;     // owned (AddRef'd)
        std::thread m_worker;
        std::mutex m_mutex;
        std::queue<IUnknown*> m_pendingTokens;      // tokens from RequestSample
        bool m_started = false;
        bool m_shutdown = false;
        bool m_stopWorker = false;
        LONGLONG m_startTime100ns = 0;
    };

    // NOTE: IMFMediaStream already derives from IMFMediaEventGenerator,
    // so it must NOT be listed again (C2250 duplicate base class).
    class CamLinkMediaStream final : public ComObject, public IMFMediaStream, public IMFMediaTypeHandler
    {
    public:
        explicit CamLinkMediaStream(CamLinkMediaSource* source);
        ~CamLinkMediaStream() override;
        // IUnknown (most-derived override: fills every IUnknown slot)
        ULONG STDMETHODCALLTYPE AddRef() override;
        ULONG STDMETHODCALLTYPE Release() override;
        HRESULT STDMETHODCALLTYPE QueryInterface(REFIID riid, void** ppv) override;
        // IMFMediaEventGenerator
        HRESULT STDMETHODCALLTYPE BeginGetEvent(IMFAsyncCallback* cb, IUnknown* state) override;
        HRESULT STDMETHODCALLTYPE EndGetEvent(IMFAsyncResult* result, IMFMediaEvent** evt) override;
        HRESULT STDMETHODCALLTYPE GetEvent(DWORD flags, IMFMediaEvent** evt) override;
        HRESULT STDMETHODCALLTYPE QueueEvent(MediaEventType type, REFGUID guid, HRESULT hr, const PROPVARIANT* value) override;
        // IMFMediaStream
        HRESULT STDMETHODCALLTYPE GetMediaSource(IMFMediaSource** source) override;
        HRESULT STDMETHODCALLTYPE GetStreamDescriptor(IMFStreamDescriptor** descriptor) override;
        HRESULT STDMETHODCALLTYPE RequestSample(IUnknown* token) override;
        // IMFMediaTypeHandler
        HRESULT STDMETHODCALLTYPE IsMediaTypeSupported(IMFMediaType* type, IMFMediaType** closest) override;
        HRESULT STDMETHODCALLTYPE GetMediaTypeCount(DWORD* count) override;
        HRESULT STDMETHODCALLTYPE GetMediaTypeByIndex(DWORD index, IMFMediaType** type) override;
        HRESULT STDMETHODCALLTYPE SetCurrentMediaType(IMFMediaType* type) override;
        HRESULT STDMETHODCALLTYPE GetCurrentMediaType(IMFMediaType** type) override;
        HRESULT STDMETHODCALLTYPE GetMajorType(GUID* type) override;
        // Called by the source worker to deliver one sample.
        HRESULT DeliverSample(IMFSample* sample);
        IMFMediaType* CurrentType() const { return m_currentType; }
        void SetStreamDescriptor(IMFStreamDescriptor* d) { m_descriptor = d; }
    private:
        CamLinkMediaSource* m_source = nullptr; // not owned (source owns stream)
        IMFMediaEventQueue* m_eventQueue = nullptr;
        IMFStreamDescriptor* m_descriptor = nullptr;
        IMFMediaType* m_currentType = nullptr;
        bool m_started = false;
        friend class CamLinkMediaSource;
    };

    class CamLinkClassFactory final : public ComObject, public IClassFactory
    {
    public:
        explicit CamLinkClassFactory(REFCLSID clsid) : m_clsid(clsid) {}
        // IUnknown (most-derived override: fills every IUnknown slot)
        ULONG STDMETHODCALLTYPE AddRef() override;
        ULONG STDMETHODCALLTYPE Release() override;
        HRESULT STDMETHODCALLTYPE QueryInterface(REFIID riid, void** ppv) override;
        HRESULT STDMETHODCALLTYPE CreateInstance(IUnknown* outer, REFIID riid, void** ppv) override;
        HRESULT STDMETHODCALLTYPE LockServer(BOOL lock) override;
    private:
        CLSID m_clsid;
    };

    // Media types offered, in preference order. NV12 first: it is the
    // native format of the decoder, so no conversion. RGB32 is offered
    // because some older consumers only accept it.
    HRESULT CreateCamLinkMediaType(UINT32 width, UINT32 height, UINT32 fpsNum, UINT32 fpsDen, const GUID& subtype, IMFMediaType** out);
}
