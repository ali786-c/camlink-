// CamLink.VirtualCamera / dllmain.cpp
// COM server entry points for CamLinkVirtualCamera.dll + the exported
// CamLink_* registrar functions used by CamLink.exe and the installer.
//
// Registration (DllRegisterServer, called by regsvr32 as admin):
//   HKLM\SOFTWARE\Classes\CLSID\{34DA4ADD-9520-486F-9F9E-5D48E777B654}
//     (Default) = "CamLink Camera Media Source Activate"
//     \InprocServer32 (Default) = <full path to this DLL>
//     \InprocServer32 ThreadingModel = "Both"
//   ... and the same for {34DA4ADD-9520-486F-9F9E-5D48E777B655} (source class).
// HKLM is required: the DLL is loaded by Frame Server (Local Service /
// Local System), which cannot see HKCU registrations. This matches
// Microsoft's VirtualCamera sample (its MSI writes the same keys).
// The DLL path is written from the module's own location at registration
// time, so the installer only needs to copy the file and run regsvr32.
#include <windows.h>
#include <objbase.h>
#include <string>
#include "MediaSource.h"
#include "VirtualCameraRegistrar.h"

static HMODULE g_module = nullptr;
static long g_serverLocks = 0;

static std::wstring DllPath()
{
    wchar_t path[MAX_PATH] = {};
    GetModuleFileNameW(g_module, path, MAX_PATH);
    return path;
}

static HRESULT RegisterClsid(const GUID& clsid, const wchar_t* description)
{
    wchar_t clsidStr[64] = {};
    StringFromGUID2(clsid, clsidStr, 64);
    std::wstring base = L"SOFTWARE\\Classes\\CLSID\\";
    base += clsidStr;
    HKEY key = nullptr;
    LONG res = RegCreateKeyExW(HKEY_LOCAL_MACHINE, base.c_str(), 0, nullptr, 0, KEY_WRITE, nullptr, &key, nullptr);
    if (res != ERROR_SUCCESS) return HRESULT_FROM_WIN32(res);
    RegSetValueExW(key, nullptr, 0, REG_SZ, reinterpret_cast<const BYTE*>(description),
        (DWORD)((wcslen(description) + 1) * sizeof(wchar_t)));
    RegCloseKey(key);

    std::wstring server = base + L"\\InprocServer32";
    res = RegCreateKeyExW(HKEY_LOCAL_MACHINE, server.c_str(), 0, nullptr, 0, KEY_WRITE, nullptr, &key, nullptr);
    if (res != ERROR_SUCCESS) return HRESULT_FROM_WIN32(res);
    std::wstring path = DllPath();
    RegSetValueExW(key, nullptr, 0, REG_SZ, reinterpret_cast<const BYTE*>(path.c_str()),
        (DWORD)((path.size() + 1) * sizeof(wchar_t)));
    RegSetValueExW(key, L"ThreadingModel", 0, REG_SZ, reinterpret_cast<const BYTE*>(L"Both"),
        (DWORD)((wcslen(L"Both") + 1) * sizeof(wchar_t)));
    RegCloseKey(key);
    return S_OK;
}

static HRESULT UnregisterClsid(const GUID& clsid)
{
    wchar_t clsidStr[64] = {};
    StringFromGUID2(clsid, clsidStr, 64);
    std::wstring base = L"SOFTWARE\\Classes\\CLSID\\";
    base += clsidStr;
    RegDeleteTreeW(HKEY_LOCAL_MACHINE, (base + L"\\InprocServer32").c_str());
    LONG res = RegDeleteKeyW(HKEY_LOCAL_MACHINE, base.c_str());
    return (res == ERROR_SUCCESS || res == ERROR_FILE_NOT_FOUND) ? S_OK : HRESULT_FROM_WIN32(res);
}

extern "C" HRESULT __stdcall DllGetClassObject(REFCLSID rclsid, REFIID riid, void** ppv)
{
    if (!ppv) return E_POINTER;
    if (rclsid != CamLink::CLSID_CamLinkActivate && rclsid != CamLink::CLSID_CamLinkMediaSource)
        return CLASS_E_CLASSNOTAVAILABLE;
    auto* factory = new (std::nothrow) CamLink::CamLinkClassFactory(rclsid);
    if (!factory) return E_OUTOFMEMORY;
    HRESULT hr = factory->QueryInterface(riid, ppv);
    factory->Release();
    return hr;
}

extern "C" HRESULT __stdcall DllCanUnloadNow()
{
    // Always S_FALSE: Frame Server holds this DLL for as long as any app
    // has the camera open, and an unload mid-stream would kill the camera.
    // The DLL is unloaded when its host process exits; there is no safe
    // moment to unload it earlier.
    (void)g_serverLocks;
    return S_FALSE;
}

extern "C" HRESULT __stdcall DllRegisterServer()
{
    HRESULT hr = RegisterClsid(CamLink::CLSID_CamLinkActivate, L"CamLink Camera Media Source Activate");
    if (SUCCEEDED(hr)) hr = RegisterClsid(CamLink::CLSID_CamLinkMediaSource, L"CamLink Camera Media Source");
    return hr;
}

extern "C" HRESULT __stdcall DllUnregisterServer()
{
    HRESULT hr = UnregisterClsid(CamLink::CLSID_CamLinkActivate);
    HRESULT hr2 = UnregisterClsid(CamLink::CLSID_CamLinkMediaSource);
    return SUCCEEDED(hr) ? hr2 : hr;
}

BOOL APIENTRY DllMain(HMODULE module, DWORD reason, LPVOID /*reserved*/)
{
    if (reason == DLL_PROCESS_ATTACH)
    {
        g_module = module;
        DisableThreadLibraryCalls(module);
    }
    return TRUE;
}
