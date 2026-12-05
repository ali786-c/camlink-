using System.Collections.ObjectModel;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Threading;
using CamLink.Windows.Models;
using CamLink.Windows.Protocol;
using CamLink.Windows.Services;

namespace CamLink.Windows;

/// <summary>
/// Main window: wires Discovery + PhoneClient + H264Decoder + FrameHub +
/// VirtualCameraManager together. Data flow (one thread per stage):
///   PhoneClient (network thread) -> jitter buffer -> VideoPacketReceived
///   -> H264Decoder.Decode (decoder thread, same callback thread)
///   -> FrameDecoded -> UI thread: preview render + FrameHub.Publish
///   -> shared memory -> native media source -> Zoom / Meet / Teams.
///
/// Lifecycle rules:
///   * The virtual camera is registered + started on the FIRST decoded
///     frame, not on Connect: a camera that exists but never produces
///     frames shows as a black camera in Zoom. Starting it with live
///     frames avoids that.
///   * On Disconnect the camera is STOPPED (not unregistered): unregister
///     needs admin and would force every app to re-enumerate. Stop keeps
///     the registration for the next session; the installer removes it.
///   * The decoder is rebuilt whenever the negotiated resolution changes
///     (phone "hello" or a Quality change). A stale decoder is the most
///     common cause of a frozen preview, so rebuilds are explicit.
/// </summary>
public partial class MainWindow : Window
{
    private readonly DiscoveryService _discovery = new();
    private readonly PhoneClient _client = new();
    private readonly H264Decoder _decoder = new();
    private readonly FrameHub _frameHub = new();
    private readonly PreviewRenderer _preview = new();
    private readonly VirtualCameraManager _virtualCamera = new();
    private readonly ObservableCollection<PhoneDevice> _devices = new();

    private VideoSettings _settings = VideoSettings.Presets[1]; // 720p30
    private PhoneDevice? _selectedDevice;
    private string _camera = "back";
    private bool _flash;
    private bool _virtualCameraStarted;
    private DateTimeOffset _connectedAt;
    private readonly DispatcherTimer _statsTimer = new() { Interval = TimeSpan.FromSeconds(1) };

    public MainWindow()
    {
        InitializeComponent();
        DeviceCombo.ItemsSource = _devices;
        QualityCombo.ItemsSource = VideoSettings.Presets.Select(p => p.Label).ToList();
        QualityCombo.SelectedIndex = 1;
        CameraStatusText.Text = $"Virtual camera: {_virtualCamera.Status}";

        _discovery.DeviceFound += OnDeviceFound;
        _client.StateChanged += (state, message) => Dispatcher.Invoke(() =>
        {
            StatusText.Text = $"{state}: {message}";
            ConnectButton.IsEnabled = state is ConnectionState.Disconnected or ConnectionState.Failed;
            DisconnectButton.IsEnabled = state is ConnectionState.Connected or ConnectionState.Connecting or ConnectionState.Reconnecting;
        });
        _client.AuthFailed += () => Dispatcher.Invoke(() =>
            MessageBox.Show("Wrong pairing token. Open the phone app, show the QR code again, and paste the new token.",
                "CamLink", MessageBoxButton.OK, MessageBoxImage.Warning));
        _client.PhoneStatusReceived += OnPhoneStatus;
        _client.VideoPacketReceived += packet => _decoder.Decode(packet);
        _decoder.FrameDecoded += OnFrameDecoded;
        _decoder.DecoderError += error => Dispatcher.Invoke(() =>
        {
            StatusText.Text = $"Decoder: {error}";
            if (error.Contains("keyframe", StringComparison.OrdinalIgnoreCase))
                _ = _client.RequestKeyframeAsync();
        });

        _statsTimer.Tick += (_, _) =>
        {
            var (bytes, packets) = _client.VideoStats;
            StatsText.Text = _client.State == ConnectionState.Connected
                ? $"Connected {_connectedAt:HH:mm:ss} | {_settings.Label} | {packets} packets | {bytes / 1024} KB received | virtual camera: {(_virtualCameraStarted ? "live" : "starting…")}"
                : string.Empty;
        };
        _statsTimer.Start();

        _discovery.Start();
        try { _frameHub.Start(); }
        catch (Exception ex) { StatusText.Text = $"Shared memory could not be created: {ex.Message}"; }
        RefreshButton_Click(this, new RoutedEventArgs());
    }

    private void OnDeviceFound(PhoneDevice device) => Dispatcher.Invoke(() =>
    {
        if (_devices.Any(d => d.IpAddress == device.IpAddress)) return;
        _devices.Add(device);
        DeviceCombo.SelectedItem ??= device;
    });

    private void OnPhoneStatus(ControlMessage msg)
    {
        // The phone's "hello" after auth carries model / maxZoom / flash support.
        if (msg.Command == "hello")
        {
            Dispatcher.Invoke(() =>
            {
                if (msg.MaxZoom is { } max)
                {
                    ZoomSlider.Maximum = Math.Max(1, max);
                    ZoomSlider.ToolTip = $"Zoom 1x-{max:0.0}x";
                }
                if (msg.HasFlash == false) FlashButton.IsEnabled = false;
                if (msg.Width is { } w && msg.Height is { } h && (w != _settings.Width || h != _settings.Height))
                {
                    // Phone negotiated a different size than requested: rebuild the decoder.
                    _settings = new VideoSettings { Width = w, Height = h, Fps = msg.Fps ?? _settings.Fps, BitrateKbps = _settings.BitrateKbps };
                    _decoder.Start(w, h, _settings.Fps);
                    SyncQualityCombo();
                }
            });
        }
    }

    private void OnFrameDecoded(byte[] nv12, int width, int height, long timestamp100ns)
    {
        // FrameDecoded fires on the decoder thread; rendering + publishing
        // must happen on the UI thread (WriteableBitmap rule). The copy is
        // cheap (one NV12 frame) and keeps the decoder thread unblocked.
        var copy = nv12.ToArray();
        Dispatcher.Invoke(() =>
        {
            _preview.Render(copy, width, height);
            PreviewImage.Source = _preview.Bitmap;
            try { _frameHub.Publish(copy, width, height, timestamp100ns); } catch { /* camera feed only */ }
            if (!_virtualCameraStarted)
            {
                _virtualCameraStarted = _virtualCamera.EnsureRegisteredAndStarted();
                CameraStatusText.Text = $"Virtual camera: {_virtualCamera.Status}";
            }
        });
    }

    private async void ConnectButton_Click(object sender, RoutedEventArgs e)
    {
        var device = ResolveDevice();
        if (device is null)
        {
            MessageBox.Show("No phone selected. Pick a discovered phone or type its IP address.",
                "CamLink", MessageBoxButton.OK, MessageBoxImage.Warning);
            return;
        }
        if (string.IsNullOrWhiteSpace(device.Token))
        {
            MessageBox.Show("Pairing token is missing. Open the CamLink app on the phone, tap Pair, and paste the token.",
                "CamLink", MessageBoxButton.OK, MessageBoxImage.Warning);
            return;
        }
        _selectedDevice = device;
        _connectedAt = DateTimeOffset.Now;
        _decoder.Start(_settings.Width, _settings.Height, _settings.Fps);
        ConnectButton.IsEnabled = false;
        try
        {
            await _client.ConnectAsync(device).ConfigureAwait(false);
        }
        catch (Exception ex)
        {
            Dispatcher.Invoke(() => StatusText.Text = $"Connect failed: {ex.Message}");
        }
    }

    private void DisconnectButton_Click(object sender, RoutedEventArgs e)
    {
        _client.Disconnect();
        _decoder.Stop(); // Stop, not Dispose: the user may Connect again in this session.
        try { _frameHub.StopPublishing(); } catch { /* already stopped */ }
        if (_virtualCameraStarted)
        {
            _virtualCamera.Stop();
            _virtualCameraStarted = false;
            CameraStatusText.Text = $"Virtual camera: {_virtualCamera.Status}";
        }
        PreviewImage.Source = null;
        ConnectButton.IsEnabled = true;
        DisconnectButton.IsEnabled = false;
    }

    private PhoneDevice? ResolveDevice()
    {
        // Prefer the selected discovered device; fall back to the manual box.
        if (DeviceCombo.SelectedItem is PhoneDevice selected)
        {
            if (!string.IsNullOrWhiteSpace(TokenBox.Text)) selected.Token = TokenBox.Text.Trim();
            return selected;
        }
        var manual = DiscoveryService.ParseManualEntry(ManualIpBox.Text.Trim(), TokenBox.Text.Trim());
        return manual;
    }

    private void DeviceCombo_SelectionChanged(object sender, SelectionChangedEventArgs e)
    {
        if (DeviceCombo.SelectedItem is PhoneDevice d && !string.IsNullOrWhiteSpace(d.Token))
            TokenBox.Text = d.Token;
    }

    private void RefreshButton_Click(object sender, RoutedEventArgs e)
    {
        _discovery.Start(); // no-op if already running; re-broadcasts the query
        StatusText.Text = "Discovering phones on this WiFi network… (or type the IP manually)";
    }

    private async void QualityCombo_SelectionChanged(object sender, SelectionChangedEventArgs e)
    {
        if (QualityCombo.SelectedIndex < 0) return;
        _settings = VideoSettings.Presets[QualityCombo.SelectedIndex];
        if (_client.State != ConnectionState.Connected) return;
        _decoder.Start(_settings.Width, _settings.Height, _settings.Fps);
        await _client.SetResolutionAsync(_settings).ConfigureAwait(false);
    }

    private void SyncQualityCombo()
    {
        var idx = VideoSettings.Presets.ToList().FindIndex(p => p.Width == _settings.Width && p.Height == _settings.Height);
        if (idx >= 0) QualityCombo.SelectedIndex = idx;
    }

    private async void SwitchCameraButton_Click(object sender, RoutedEventArgs e)
    {
        _camera = _camera == "back" ? "front" : "back";
        if (_client.State == ConnectionState.Connected)
            await _client.SwitchCameraAsync(_camera).ConfigureAwait(false);
    }

    private async void FlashButton_Click(object sender, RoutedEventArgs e)
    {
        _flash = !_flash;
        FlashButton.Content = $"Flash: {(_flash ? "on" : "off")}";
        if (_client.State == ConnectionState.Connected)
            await _client.SetFlashAsync(_flash).ConfigureAwait(false);
    }

    private async void ZoomSlider_ValueChanged(object sender, RoutedPropertyChangedEventArgs<double> e)
    {
        if (_client.State != ConnectionState.Connected) return;
        await _client.SetZoomAsync((float)e.NewValue).ConfigureAwait(false);
    }

    private void MirrorCheck_Changed(object sender, RoutedEventArgs e)
    {
        _preview.Mirror = MirrorCheck.IsChecked == true;
        _preview.FlipVertical = FlipCheck.IsChecked == true;
        _frameHub.Mirror = _preview.Mirror;
        _frameHub.FlipVertical = _preview.FlipVertical;
    }

    private async void AudioMuteCheck_Changed(object sender, RoutedEventArgs e)
    {
        // Phase 2: the phone streams Opus mic audio and honours this.
        // Phase 1: the control message is still sent so the phone can mute
        // its mic early; there is no audio path on the PC yet.
        if (_client.State != ConnectionState.Connected) return;
        await _client.SendControlAsync(new ControlMessage
        {
            Command = "audio_mute",
            Muted = AudioMuteCheck.IsChecked == true,
        }).ConfigureAwait(false);
    }

    protected override void OnClosed(EventArgs e)
    {
        _statsTimer.Stop();
        _client.Dispose();
        _decoder.Dispose();
        _frameHub.Dispose();
        _discovery.Dispose();
        if (_virtualCameraStarted) _virtualCamera.Stop();
        base.OnClosed(e);
    }
}
