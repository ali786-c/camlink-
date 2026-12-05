using System.IO;
using System.Net;
using System.Net.Sockets;
using System.Text;
using CamLink.Windows.Models;
using CamLink.Windows.Protocol;

namespace CamLink.Windows.Services;

/// <summary>
/// Discovers CamLink phones on the local network.
///
/// Primary: mDNS. The phone advertises _camlink._tcp.local (port 19377) with
/// TXT records name= / model=. This implementation sends a standard mDNS
/// query to 224.0.0.251:5353 and parses PTR / SRV / A / TXT answers by hand
/// (no third-party Zeroconf dependency, so the app stays self-contained).
/// Only the fields we need are parsed; unknown record types are skipped by
/// length, so a chatty network cannot break discovery.
///
/// Fallback: manual IP entry (and QR, which is just a manual entry carrying
/// the token: camlink://IP:19377?token=...). Recent devices are kept by the
/// UI layer, not here.
/// </summary>
public sealed class DiscoveryService : IDisposable
{
    public event Action<PhoneDevice>? DeviceFound;

    private UdpClient? _udp;
    private CancellationTokenSource? _cts;
    private readonly Dictionary<string, PhoneDevice> _seen = new(StringComparer.OrdinalIgnoreCase);
    private bool _disposed;

    public IReadOnlyCollection<PhoneDevice> SeenDevices => _seen.Values.ToList();

    /// <summary>Start listening for mDNS answers and broadcast one query. Safe to call twice.</summary>
    public void Start()
    {
        if (_cts is not null) return;
        _cts = new CancellationTokenSource();
        _ = ListenLoopAsync(_cts.Token);
        _ = QueryLoopAsync(_cts.Token);
    }

    public void Stop()
    {
        _cts?.Cancel();
        _cts?.Dispose();
        _cts = null;
        try { _udp?.Close(); } catch { /* socket already closed */ }
        _udp = null;
    }

    /// <summary>Parse a manual / QR entry. QR format: camlink://192.168.1.5:19377?token=XXXX</summary>
    public static PhoneDevice? ParseManualEntry(string text, string? tokenOverride = null)
    {
        if (string.IsNullOrWhiteSpace(text)) return null;
        text = text.Trim();
        string? token = tokenOverride;
        if (text.StartsWith("camlink://", StringComparison.OrdinalIgnoreCase))
        {
            var rest = text["camlink://".Length..];
            var q = rest.IndexOf('?');
            if (q >= 0)
            {
                foreach (var part in rest[(q + 1)..].Split('&', StringSplitOptions.RemoveEmptyEntries))
                {
                    var kv = part.Split('=', 2);
                    if (kv.Length == 2 && kv[0] == "token") token = Uri.UnescapeDataString(kv[1]);
                }
                rest = rest[..q];
            }
            text = rest;
        }
        var hostPort = text.Split(':', 2);
        if (!IPAddress.TryParse(hostPort[0], out var ip) || ip.AddressFamily != AddressFamily.InterNetwork)
            return null;
        var port = CamLinkProtocol.Port;
        if (hostPort.Length == 2 && (!int.TryParse(hostPort[1], out port) || port is < 1 or > 65535))
            return null;
        return new PhoneDevice
        {
            Name = $"Phone ({ip})",
            IpAddress = ip.ToString(),
            Port = port,
            Token = token,
            Source = DiscoverySource.Manual,
        };
    }

    private async Task ListenLoopAsync(CancellationToken ct)
    {
        try
        {
            _udp = new UdpClient(5353);
            _udp.JoinMulticastGroup(IPAddress.Parse("224.0.0.251"));
            while (!ct.IsCancellationRequested)
            {
                var result = await _udp.ReceiveAsync(ct).ConfigureAwait(false);
                foreach (var device in ParseMdnsResponse(result.Buffer))
                {
                    lock (_seen)
                    {
                        if (_seen.TryGetValue(device.IpAddress, out var existing))
                        {
                            existing.LastSeen = DateTimeOffset.UtcNow;
                            if (!string.IsNullOrEmpty(device.Name)) existing.Name = device.Name;
                        }
                        else _seen[device.IpAddress] = device;
                    }
                    DeviceFound?.Invoke(device);
                }
            }
        }
        catch (OperationCanceledException) { /* stopping */ }
        catch (SocketException) { /* no multicast on this network; manual entry still works */ }
        catch (ObjectDisposedException) { /* stopping */ }
    }

    private async Task QueryLoopAsync(CancellationToken ct)
    {
        // mDNS query for _camlink._tcp.local, PTR. Sent every 5s while discovering.
        var query = BuildMdnsQuery("_camlink._tcp.local");
        var endpoint = new IPEndPoint(IPAddress.Parse("224.0.0.251"), 5353);
        using var sender = new UdpClient();
        while (!ct.IsCancellationRequested)
        {
            try { await sender.SendAsync(query, endpoint, ct).ConfigureAwait(false); }
            catch (OperationCanceledException) { break; }
            catch (SocketException) { break; }
            try { await Task.Delay(TimeSpan.FromSeconds(5), ct).ConfigureAwait(false); }
            catch (OperationCanceledException) { break; }
        }
    }

    private static byte[] BuildMdnsQuery(string name)
    {
        using var ms = new MemoryStream();
        using var w = new BinaryWriter(ms);
        w.Write((ushort)0);                       // transaction ID (0 for mDNS)
        w.Write((ushort)0);                       // flags
        w.Write((ushort)1);                       // QDCOUNT
        w.Write((ushort)0); w.Write((ushort)0); w.Write((ushort)0); // AN/NS/ARCOUNT
        foreach (var label in name.Split('.'))
        {
            var bytes = Encoding.UTF8.GetBytes(label);
            w.Write((byte)bytes.Length);
            w.Write(bytes);
        }
        w.Write((byte)0);
        w.Write((ushort)12); // QTYPE PTR
        w.Write((ushort)1);  // QCLASS IN
        return ms.ToArray();
    }

    /// <summary>Minimal mDNS answer parser: extracts A records + TXT name for _camlink instances.</summary>
    internal static IEnumerable<PhoneDevice> ParseMdnsResponse(byte[] packet)
    {
        var devices = new List<PhoneDevice>();
        try
        {
            if (packet.Length < 12) return devices;
            int anCount = (packet[6] << 8) | packet[7];
            int pos = 12;
            // Skip the question section.
            for (int q = 0; q < ((packet[4] << 8) | packet[5]); q++)
            {
                pos = SkipName(packet, pos);
                pos += 4;
            }
            string? instanceName = null;
            string? hostName = null;
            string? ip = null;
            for (int a = 0; a < anCount && pos + 10 <= packet.Length; a++)
            {
                pos = SkipName(packet, pos);
                ushort type = (ushort)((packet[pos] << 8) | packet[pos + 1]);
                int rdLength = (packet[pos + 8] << 8) | packet[pos + 9];
                pos += 10;
                if (pos + rdLength > packet.Length) break;
                int rdata = pos;
                if (type == 1 && rdLength == 4) // A
                    ip = $"{packet[rdata]}.{packet[rdata + 1]}.{packet[rdata + 2]}.{packet[rdata + 3]}";
                else if (type == 33) // SRV: priority/weight/port + target name
                    hostName = ReadName(packet, rdata + 6, out _);
                else if (type == 16) // TXT: length-prefixed "name=..." strings
                    instanceName ??= ReadTxtName(packet, rdata, rdLength);
                else if (type == 12) // PTR: target instance name
                    instanceName ??= ReadName(packet, rdata, out _);
                pos += rdLength;
            }
            if (ip is not null)
            {
                devices.Add(new PhoneDevice
                {
                    Name = instanceName ?? hostName ?? $"Phone ({ip})",
                    IpAddress = ip,
                    Source = DiscoverySource.Mdns,
                });
            }
        }
        catch (IndexOutOfRangeException) { /* malformed packet: ignore */ }
        catch (ArgumentOutOfRangeException) { /* malformed packet: ignore */ }
        return devices;
    }

    private static int SkipName(byte[] p, int pos)
    {
        while (pos < p.Length && p[pos] != 0)
        {
            if ((p[pos] & 0xC0) == 0xC0) return pos + 2; // compression pointer
            pos += 1 + p[pos];
        }
        return Math.Min(pos + 1, p.Length);
    }

    private static string? ReadName(byte[] p, int pos, out int end)
    {
        var sb = new StringBuilder();
        end = pos;
        while (pos < p.Length && p[pos] != 0)
        {
            if ((p[pos] & 0xC0) == 0xC0)
            {
                int target = ((p[pos] & 0x3F) << 8) | p[pos + 1];
                end = pos + 2;
                var inner = ReadName(p, target, out _);
                if (inner is not null) sb.Append(inner);
                return sb.ToString();
            }
            int len = p[pos++];
            if (pos + len > p.Length) break;
            if (sb.Length > 0) sb.Append('.');
            sb.Append(Encoding.UTF8.GetString(p, pos, len));
            pos += len;
        }
        end = Math.Min(pos + 1, p.Length);
        return sb.Length == 0 ? null : sb.ToString();
    }

    private static string? ReadTxtName(byte[] p, int start, int length)
    {
        int pos = start, end = start + length;
        while (pos < end)
        {
            int len = p[pos++];
            if (len == 0 || pos + len > end) break;
            var text = Encoding.UTF8.GetString(p, pos, len);
            pos += len;
            if (text.StartsWith("name=", StringComparison.OrdinalIgnoreCase))
                return text["name=".Length..];
        }
        return null;
    }

    public void Dispose()
    {
        if (_disposed) return;
        _disposed = true;
        Stop();
    }
}
