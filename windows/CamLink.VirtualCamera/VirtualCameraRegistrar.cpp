// CamLink.VirtualCamera / VirtualCameraRegistrar.cpp
// MFCreateVirtualCamera wrapper. See VirtualCameraRegistrar.h for the
// parameter contract. Verified against Microsoft Learn:
//   MFCreateVirtualCamera (mfvirtualcamera.h, mfsensorgroup.lib)
//   - type: MFVirtualCameraType_SoftwareCameraSource (only supported type)
//   - lifetime System: camera persists across reboots until Remove()
//   - access AllUsers: needs admin; CurrentUser would work without admin
//     but the camera would be visible only to that user
//   - friendlyName: Windows appends "Windows Virtual Camera" itself
//   - sourceId: CLSID string of CamLinkMediaSourceActivate in this DLL
// The IMFVirtualCamera instance is kept in a process-wide variable: Start
// and Stop act on the same instance that Register created, because
// MFCreateVirtualCamera is keyed off its parameters and re-opening with
// the same parameters returns the existing camera.
#include "VirtualCameraRegistrar.h"
#include "MediaSource.h"
#include <mfapi.h>
#include <mfvirtualcamera.h>
#include <ks.h>
#include <ksmedia.h>

static IMFVirtualCamera* g_camera = nullptr; // owned; released by Unregister/Stop paths

static HRESULT GetOrCreateCamera(IMFVirtualCamera** out)
{
    if (g_camera)
    {
        g_camera->AddRef();
        *out = g_camera;
        return S_OK;
    }
    HRESULT hr = MFCreateVirtualCamera(
        MFVirtualCameraType_SoftwareCameraSource,
        MFVirtualCameraLifetime_System,
        MFVirtualCameraAccess_AllUsers,
        L"CamLink Camera",
        L"{34DA4ADD-9520-486F-9F9E-5D48E777B654}",
        nullptr, 0, // categories: nullptr = VIDEO_CAMERA + VIDEO + CAPTURE
        &g_camera);
    if (FAILED(hr)) return hr;
    g_camera->AddRef();
    *out = g_camera;
    return S_OK;
}

extern "C" HRESULT __stdcall CamLink_RegisterCamera()
{
    IMFVirtualCamera* camera = nullptr;
    HRESULT hr = GetOrCreateCamera(&camera);
    if (SUCCEEDED(hr))
    {
        // Registering is not enough: Start() makes the camera enumerable
        // and activatable. Register + Start are separate steps by design.
        hr = camera->Start(nullptr);
        camera->Release();
    }
    return hr;
}

extern "C" HRESULT __stdcall CamLink_UnregisterCamera()
{
    IMFVirtualCamera* camera = nullptr;
    HRESULT hr = GetOrCreateCamera(&camera);
    if (SUCCEEDED(hr))
    {
        hr = camera->Remove();
        camera->Shutdown();
        camera->Release();
    }
    if (g_camera)
    {
        g_camera->Release();
        g_camera = nullptr;
    }
    return hr;
}

extern "C" HRESULT __stdcall CamLink_StartCamera()
{
    IMFVirtualCamera* camera = nullptr;
    HRESULT hr = GetOrCreateCamera(&camera);
    if (SUCCEEDED(hr))
    {
        hr = camera->Start(nullptr);
        camera->Release();
    }
    return hr;
}

extern "C" HRESULT __stdcall CamLink_StopCamera()
{
    if (!g_camera) return S_OK; // never created in this process: nothing to stop
    HRESULT hr = g_camera->Stop();
    return hr;
}

extern "C" HRESULT __stdcall CamLink_IsCameraRegistered(BOOL* registered)
{
    // Precise check, no side effects: enumerate video-capture devices and
    // look for a friendly name containing "CamLink". (An earlier draft
    // probed by creating + starting the camera; that was wrong - a check
    // must never create the thing it checks for.)
    if (!registered) return E_POINTER;
    *registered = FALSE;
    IMFAttributes* attrs = nullptr;
    HRESULT hr = MFCreateAttributes(&attrs, 1);
    if (FAILED(hr)) return hr;
    hr = attrs->SetGUID(MF_DEVSOURCE_ATTRIBUTE_SOURCE_TYPE, MF_DEVSOURCE_ATTRIBUTE_SOURCE_TYPE_VIDCAP_GUID);
    IMFActivate** devices = nullptr;
    UINT32 count = 0;
    if (SUCCEEDED(hr)) hr = MFEnumDeviceSources(attrs, &devices, &count);
    if (SUCCEEDED(hr))
    {
        for (UINT32 i = 0; i < count; ++i)
        {
            WCHAR name[256] = {};
            UINT32 len = 0;
            if (SUCCEEDED(devices[i]->GetString(MF_DEVSOURCE_ATTRIBUTE_FRIENDLY_NAME, name, 256, &len)))
            {
                if (wcsstr(name, L"CamLink") != nullptr) *registered = TRUE;
            }
            devices[i]->Release();
        }
        CoTaskMemFree(devices);
    }
    attrs->Release();
    return hr;
}
