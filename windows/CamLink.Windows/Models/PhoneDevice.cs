namespace CamLink.Windows.Models;

/// <summary>One discovered CamLink phone. Source: mDNS, QR/manual entry, or recent list.</summary>
public sealed class PhoneDevice
{
    public required string Name { get; set; }          // e.g. "Pixel 8 - CamLink" or "Phone (192.168.1.5)"
    public required string IpAddress { get; set; }     // IPv4, e.g. 192.168.1.5
    public int Port { get; set; } = Protocol.CamLinkProtocol.Port;
    public string? Token { get; set; }                 // pairing token, null until paired
    public DiscoverySource Source { get; set; } = DiscoverySource.Manual;
    public DateTimeOffset LastSeen { get; set; } = DateTimeOffset.UtcNow;

    public string DisplayName => $"{Name}  ({IpAddress})";
    public override string ToString() => DisplayName;
}

public enum DiscoverySource { Mdns, QrCode, Manual, Recent }

public enum ConnectionState
{
    Disconnected,
    Discovering,
    Connecting,
    Authenticating,
    Connected,      // video flowing
    Reconnecting,
    Failed,
}

public sealed class VideoSettings
{
    public int Width { get; set; } = 1280;
    public int Height { get; set; } = 720;
    public int Fps { get; set; } = 30;
    public int BitrateKbps { get; set; } = 4000;

    public string Label => $"{Width}x{Height} {Fps}fps";

    public static readonly VideoSettings[] Presets =
    {
        new() { Width = 640,  Height = 480,  Fps = 30, BitrateKbps = 1500 },
        new() { Width = 1280, Height = 720,  Fps = 30, BitrateKbps = 4000 },
        new() { Width = 1280, Height = 720,  Fps = 60, BitrateKbps = 6000 },
        new() { Width = 1920, Height = 1080, Fps = 30, BitrateKbps = 8000 },
    };
}
