using System.Runtime.InteropServices;
using System.Windows;

namespace CamLink.Windows;

/// <summary>
/// Application entry point. Owns the process-wide Media Foundation
/// startup/shutdown pair: MFStartup is called once here (before any
/// H264Decoder is created) and MFShutdown once on exit. Decoders must
/// NOT call MFShutdown themselves - see H264Decoder.Dispose.
/// </summary>
public partial class App : Application
{
    [DllImport("mfplat.dll", ExactSpelling = true)]
    private static extern int MFStartup(int version, int dwFlags);

    [DllImport("mfplat.dll", ExactSpelling = true)]
    private static extern int MFShutdown();

    protected override void OnStartup(StartupEventArgs e)
    {
        // Installer / uninstaller hooks (see installer/camlink.iss).
        // /register-camera: register + start the virtual camera, then exit
        // without showing the window. /unregister-camera: remove it.
        // These run elevated from the installer; normal launches ignore them.
        if (e.Args.Length > 0)
        {
            var arg = e.Args[0].Trim().ToLowerInvariant();
            if (arg is "/register-camera" or "/unregister-camera")
            {
                var vcam = new Services.VirtualCameraManager();
                bool ok = arg == "/register-camera"
                    ? vcam.EnsureRegisteredAndStarted()
                    : vcam.Unregister();
                Environment.Exit(ok ? 0 : 1);
                return;
            }
        }

        int hr = MFStartup(0x00020070, 0); // MF_VERSION, MFSTARTUP_FULL
        if (hr != 0)
            MessageBox.Show(
                $"Media Foundation could not start (HRESULT 0x{hr:X8}).\nCamLink needs Windows 11 with Media Foundation installed.",
                "CamLink", MessageBoxButton.OK, MessageBoxImage.Error);
        base.OnStartup(e);
    }

    protected override void OnExit(ExitEventArgs e)
    {
        try { MFShutdown(); } catch { /* shutting down anyway */ }
        base.OnExit(e);
    }
}
