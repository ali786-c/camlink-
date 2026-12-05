// CamLink.VirtualCamera / VirtualCameraRegistrar.h
// Thin wrapper over MFCreateVirtualCamera (mfvirtualcamera.h,
// mfsensorgroup.lib). Called from CamLink.exe via the exported C functions
// in dllmain.cpp, and from the installer (CamLink_RegisterCamera on install,
// CamLink_UnregisterCamera on uninstall).
//
//   type:     MFVirtualCameraType_SoftwareCameraSource (only type supported)
//   lifetime: MFVirtualCameraLifetime_System - survives app exit + reboot
//   access:   MFVirtualCameraAccess_AllUsers - needs admin (installer does it)
//   friendly: "CamLink Camera" - Windows appends "Windows Virtual Camera"
//   sourceId: "{34DA4ADD-9520-486F-9F9E-5D48E777B654}" = CLSID of
//             CamLinkMediaSourceActivate in this DLL (see dllmain.cpp).
//   categories: nullptr -> KSCATEGORY_VIDEO_CAMERA + VIDEO + CAPTURE.
//
// The virtual camera is keyed off these parameters: calling Register again
// with the same parameters re-opens the existing camera instead of creating
// a duplicate. Remove() deletes it.
#pragma once
#include <windows.h>

#ifdef __cplusplus
extern "C" {
#endif

// All return HRESULT (S_OK = 0). Exported with __declspec(dllexport) in dllmain.cpp.
__declspec(dllexport) HRESULT __stdcall CamLink_RegisterCamera();
__declspec(dllexport) HRESULT __stdcall CamLink_UnregisterCamera();
__declspec(dllexport) HRESULT __stdcall CamLink_StartCamera();
__declspec(dllexport) HRESULT __stdcall CamLink_StopCamera();
__declspec(dllexport) HRESULT __stdcall CamLink_IsCameraRegistered(BOOL* registered);

#ifdef __cplusplus
}
#endif
