using System.Runtime.InteropServices;

namespace CamLink.Windows.Services;

/// <summary>
/// C# side of the virtual camera. All real work lives in the native
/// CamLink.VirtualCamera.dll (CamLink.VirtualCamera project):
///
///   CamLink_RegisterCamera()   - MFCreateVirtualCamera(SoftwareCameraSource,
///     Lifetime_System, Access_AllUsers, "CamLink Camera", source CLSID
///     {34DA4ADD-9520-486F-9F9E-5D48E777B654}, categories = VIDEO_CAMERA).
///     Lifetime_System = the camera survives app restarts and reboots until
///     explicitly removed. Access_AllUsers needs admin once (the installer
///     does this); a non-admin call with CurrentUser also works but the
///     camera is then visible only to that user.
///     NOTE (Microsoft docs): the pipeline appends "Windows Virtual Camera"
///     to the friendly name, so apps show "CamLink Camera Windows Virtual
///     Camera". That suffix is added by Windows, not by us.
///   CamLink_UnregisterCamera() - IMFVirtualCamera::Remove + Shutdown.
///   CamLink_StartCamera()      - IMFVirtualCamera::Start.
///   CamLink_StopCamera()       - IMFVirtualCamera::Stop.
///
/// The media source itself (IMFMediaSource in the DLL) is activated by the
/// Frame Server service when an app opens the camera; it pulls NV12 frames
/// from the FrameHub shared memory. This class never touches frames.
///
/// If the DLL is missing (e.g. the app was run from source without building
/// the C++ project), every call returns a clear error instead of crashing:
/// IsAvailable is false and Status explains what to build/install.
/// </summary>
public sealed class VirtualCameraManager
{
    public const string CameraFriendlyName = "CamLink Camera";
    public const string MediaSourceClsid = "{34DA4ADD-9520-486F-9F9E-5D48E777B654}";

    public bool IsAvailable { get; private set; }
    public bool IsRegistered { get; private set; }
    public bool IsStarted { get; private set; }
    public string Status { get; private set; } = "Not checked";

    private const string DllName = "CamLink.VirtualCamera.dll";

    [DllImport(DllName, ExactSpelling = true, CallingConvention = CallingConvention.StdCall)]
    private static extern int CamLink_RegisterCamera();

    [DllImport(DllName, ExactSpelling = true, CallingConvention = CallingConvention.StdCall)]
    private static extern int CamLink_UnregisterCamera();

    [DllImport(DllName, ExactSpelling = true, CallingConvention = CallingConvention.StdCall)]
    private static extern int CamLink_StartCamera();

    [DllImport(DllName, ExactSpelling = true, CallingConvention = CallingConvention.StdCall)]
    private static extern int CamLink_StopCamera();

    [DllImport(DllName, ExactSpelling = true, CallingConvention = CallingConvention.StdCall)]
    private static extern int CamLink_IsCameraRegistered(out int registered);

    public VirtualCameraManager()
    {
        try
        {
            int registered = 0;
            int hr = CamLink_IsCameraRegistered(out registered);
            IsAvailable = hr == 0;
            IsRegistered = hr == 0 && registered != 0;
            Status = hr == 0
                ? (IsRegistered ? "CamLink Camera is registered." : "CamLink Camera is not registered yet.")
                : $"Virtual-camera DLL error 0x{hr:X8}. Build CamLink.VirtualCamera and run the installer as admin.";
        }
        catch (DllNotFoundException)
        {
            IsAvailable = false;
            Status = "CamLink.VirtualCamera.dll not found next to CamLink.exe. Build the C++ project first.";
        }
        catch (Exception ex)
        {
            IsAvailable = false;
            Status = $"Virtual-camera check failed: {ex.Message}";
        }
    }

    /// <summary>Register (admin) + Start. Returns false with Status set on failure; never throws for HRESULTs.</summary>
    public bool EnsureRegisteredAndStarted()
    {
        if (!IsAvailable) return false;
        int hr = CamLink_RegisterCamera();
        if (hr != 0)
        {
            Status = HResultMessage(hr, "Registering the camera failed. Run CamLink as administrator once, or reinstall.");
            return false;
        }
        IsRegistered = true;
        hr = CamLink_StartCamera();
        if (hr != 0)
        {
            Status = HResultMessage(hr, "Starting the camera failed.");
            return false;
        }
        IsStarted = true;
        Status = "CamLink Camera is live. Select it in Zoom / Meet / Teams.";
        return true;
    }

    public bool Stop()
    {
        if (!IsAvailable || !IsStarted) return true;
        int hr = CamLink_StopCamera();
        IsStarted = hr == 0;
        if (hr != 0) Status = HResultMessage(hr, "Stopping the camera failed.");
        return hr == 0;
    }

    /// <summary>Remove the camera from the system (uninstall path). The DLL stays registered; only the camera entry goes.</summary>
    public bool Unregister()
    {
        if (!IsAvailable) return false;
        int hr = CamLink_UnregisterCamera();
        IsRegistered = hr == 0 ? false : IsRegistered;
        IsStarted = false;
        if (hr != 0) Status = HResultMessage(hr, "Removing the camera failed.");
        else Status = "CamLink Camera removed from the system.";
        return hr == 0;
    }

    private static string HResultMessage(int hr, string prefix)
    {
        string detail = hr switch
        {
            unchecked((int)0x80070005) => "Access denied - administrator rights are required for this step.",
            unchecked((int)0x80070490) => "Element not found - the media source DLL may not be registered (regsvr32).",
            unchecked((int)0x80070002) => "File not found - CamLink.VirtualCamera.dll is missing from Program Files.",
            _ => $"HRESULT 0x{hr:X8}.",
        };
        return $"{prefix} {detail}";
    }
}
