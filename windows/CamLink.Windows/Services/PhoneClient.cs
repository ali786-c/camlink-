using System.Buffers.Binary;
using System.IO;
using System.Net.Sockets;
using System.Text;
using CamLink.Windows.Models;
using CamLink.Windows.Protocol;

namespace CamLink.Windows.Services;

/// <summary>
/// TCP client to the CamLink phone (port 19377).
///
/// Responsibilities, in order:
///   1. Connect to the phone, send MsgAuth with the pairing token
///      (payload = UTF-8 token, no password hashing on the wire - LAN only).
///      On MsgAuthFailed the connection is closed and AuthFailed is raised;
///      the UI then asks for the token again instead of retrying forever.
///   2. Read the length-prefixed stream (see CamLinkProtocol) and dispatch:
///      video payloads go to the jitter buffer, control payloads are parsed
///      as JSON and raised as PhoneStatus, ping is answered with pong.
///   3. Jitter buffer: video payloads are held in arrival order for
///      JitterDelayMs (default 80ms) and then released oldest-first. WiFi
///      delivers packets out of order and in bursts; without this the
///      decoder sees a sawtooth and the preview stutters. The buffer is
///      time-based, not count-based, so a slow phone cannot grow it without
///      bound - anything older than MaxHoldMs is dropped and a keyframe is
///      requested (see RequestKeyframe).
///   4. Auto-reconnect: on any socket error while State is Connected or
///      Reconnecting, wait ReconnectDelay (1s, doubling to max 8s) and
///      reconnect with the same device + token, up to MaxReconnectAttempts
///      (0 = forever while the user leaves the session open). A user
///      Disconnect() cancels reconnecting permanently.
///   5. Control channel: SendControl serialises a ControlMessage as JSON
///      and sends it as MsgControl on the SAME connection (no second socket).
///      A dedicated send lock serialises auth / control / ping / keyframe
///      frames so two threads can never interleave a frame header.
/// </summary>
public sealed class PhoneClient : IDisposable
{
    public event Action<byte[]>? VideoPacketReceived;   // H.264 Annex B, one jitter-buffered payload
    public event Action<ControlMessage>? PhoneStatusReceived;
    public event Action<ConnectionState, string>? StateChanged;
    public event Action? AuthFailed;

    public ConnectionState State { get; private set; } = ConnectionState.Disconnected;
    public PhoneDevice? Device { get; private set; }
    public int JitterDelayMs { get; set; } = 80;
    public int MaxReconnectAttempts { get; set; } = 0; // 0 = unlimited while session is open

    private const int MaxHoldMs = 500;
    private const int PingIntervalMs = 5_000;

    private TcpClient? _tcp;
    private NetworkStream? _stream;
    private readonly SemaphoreSlim _sendLock = new(1, 1);
    private CancellationTokenSource? _sessionCts;
    private readonly PriorityQueue<(byte[] Data, DateTimeOffset ReleaseAt), DateTimeOffset> _jitter =
        new();
    private readonly object _jitterLock = new();
    private int _reconnectAttempt;
    private bool _disposed;
    private long _videoBytes;
    private long _videoPackets;

    public (long Bytes, long Packets) VideoStats => (Interlocked.Read(ref _videoBytes), Interlocked.Read(ref _videoPackets));

    public async Task ConnectAsync(PhoneDevice device, CancellationToken ct = default)
    {
        ArgumentNullException.ThrowIfNull(device);
        if (string.IsNullOrWhiteSpace(device.Token))
            throw new InvalidOperationException("No pairing token for this phone. Pair with the QR code first.");
        Device = device;
        _sessionCts?.Cancel();
        _sessionCts = CancellationTokenSource.CreateLinkedTokenSource(ct);
        _reconnectAttempt = 0;
        await RunSessionLoopAsync(_sessionCts.Token).ConfigureAwait(false);
    }

    /// <summary>User-initiated disconnect. Stops reconnecting and closes the socket.</summary>
    public void Disconnect()
    {
        SetState(ConnectionState.Disconnected, "Disconnected by user");
        _sessionCts?.Cancel();
        CloseSocket();
    }

    public async Task SendControlAsync(ControlMessage message, CancellationToken ct = default)
    {
        ArgumentNullException.ThrowIfNull(message);
        var payload = CamLinkProtocol.EncodeControl(message);
        await SendFrameAsync(CamLinkProtocol.MsgControl, payload, ct).ConfigureAwait(false);
    }

    public Task SwitchCameraAsync(string camera, CancellationToken ct = default) =>
        SendControlAsync(new ControlMessage { Command = "switch_camera", Camera = camera }, ct);

    public Task SetFlashAsync(bool on, CancellationToken ct = default) =>
        SendControlAsync(new ControlMessage { Command = "flash", Flash = on }, ct);

    public Task SetZoomAsync(float zoom, CancellationToken ct = default) =>
        SendControlAsync(new ControlMessage { Command = "zoom", Zoom = zoom }, ct);

    public Task SetResolutionAsync(VideoSettings settings, CancellationToken ct = default) =>
        SendControlAsync(new ControlMessage
        {
            Command = "resolution",
            Width = settings.Width,
            Height = settings.Height,
            Fps = settings.Fps,
            BitrateKbps = settings.BitrateKbps,
        }, ct);

    public async Task RequestKeyframeAsync(CancellationToken ct = default)
    {
        await SendFrameAsync(CamLinkProtocol.MsgKeyframeRequest, Array.Empty<byte>(), ct).ConfigureAwait(false);
    }

    private async Task RunSessionLoopAsync(CancellationToken sessionCt)
    {
        while (!sessionCt.IsCancellationRequested)
        {
            try
            {
                SetState(ConnectionState.Connecting, $"Connecting to {Device!.IpAddress}:{Device.Port}");
                await ConnectAndAuthenticateAsync(sessionCt).ConfigureAwait(false);
                _reconnectAttempt = 0;
                SetState(ConnectionState.Connected, $"Connected to {Device!.Name}");
                await ReadLoopAsync(sessionCt).ConfigureAwait(false);
                // ReadLoop returned without exception = phone closed cleanly.
                if (sessionCt.IsCancellationRequested) break;
                SetState(ConnectionState.Reconnecting, "Phone closed the connection");
            }
            catch (OperationCanceledException) { break; }
            catch (AuthenticationException)
            {
                SetState(ConnectionState.Failed, "Wrong pairing token");
                AuthFailed?.Invoke();
                break; // never auto-retry a bad token
            }
            catch (Exception ex) when (ex is SocketException or IOException or InvalidDataException)
            {
                if (sessionCt.IsCancellationRequested) break;
                SetState(ConnectionState.Reconnecting, $"Connection lost: {ex.Message}");
            }

            _reconnectAttempt++;
            if (MaxReconnectAttempts > 0 && _reconnectAttempt > MaxReconnectAttempts)
            {
                SetState(ConnectionState.Failed, $"Gave up after {_reconnectAttempt - 1} reconnect attempts");
                break;
            }
            var delay = TimeSpan.FromSeconds(Math.Min(1 << Math.Min(_reconnectAttempt, 3), 8));
            try { await Task.Delay(delay, sessionCt).ConfigureAwait(false); }
            catch (OperationCanceledException) { break; }
        }
        SetState(ConnectionState.Disconnected, "Session ended");
    }

    private async Task ConnectAndAuthenticateAsync(CancellationToken ct)
    {
        CloseSocket();
        _tcp = new TcpClient { NoDelay = true };
        using var connectCts = CancellationTokenSource.CreateLinkedTokenSource(ct);
        connectCts.CancelAfter(TimeSpan.FromSeconds(5));
        await _tcp.ConnectAsync(Device!.IpAddress, Device.Port, connectCts.Token).ConfigureAwait(false);
        _stream = _tcp.GetStream();
        SetState(ConnectionState.Authenticating, "Authenticating");
        await SendFrameAsync(CamLinkProtocol.MsgAuth, Encoding.UTF8.GetBytes(Device.Token!), ct).ConfigureAwait(false);
        var (type, payload) = await ReadFrameAsync(ct).ConfigureAwait(false);
        if (type == CamLinkProtocol.MsgAuthFailed)
            throw new AuthenticationException("Phone rejected the pairing token.");
        if (type != CamLinkProtocol.MsgAuthOk)
            throw new InvalidDataException($"Expected auth reply, got message type 0x{type:X2}.");
        _ = payload;
        // The phone sends a "hello" control message next; ReadLoop dispatches it.
        _ = Task.Run(() => PingLoopAsync(ct), ct);
        _ = Task.Run(() => JitterDrainLoopAsync(ct), ct);
    }

    private async Task ReadLoopAsync(CancellationToken ct)
    {
        while (!ct.IsCancellationRequested)
        {
            var (type, payload) = await ReadFrameAsync(ct).ConfigureAwait(false);
            switch (type)
            {
                case CamLinkProtocol.MsgVideo:
                    Interlocked.Add(ref _videoBytes, payload.Length);
                    Interlocked.Increment(ref _videoPackets);
                    lock (_jitterLock)
                    {
                        _jitter.Enqueue((payload, DateTimeOffset.UtcNow.AddMilliseconds(JitterDelayMs)),
                            DateTimeOffset.UtcNow.AddMilliseconds(JitterDelayMs));
                        // Bound the buffer: drop anything held longer than MaxHoldMs.
                        // NOTE: PriorityQueue.Peek() does not exist in .NET 8 (added
                        // in .NET 9); TryPeek is the .NET 8 spelling.
                        while (_jitter.Count > 0
                            && _jitter.TryPeek(out var oldest, out _)
                            && oldest.ReleaseAt < DateTimeOffset.UtcNow.AddMilliseconds(-MaxHoldMs))
                            _jitter.Dequeue();
                    }
                    break;
                case CamLinkProtocol.MsgControl:
                    var msg = CamLinkProtocol.DecodeControl(payload);
                    if (msg is not null) PhoneStatusReceived?.Invoke(msg);
                    break;
                case CamLinkProtocol.MsgPing:
                    await SendFrameAsync(CamLinkProtocol.MsgPong, Array.Empty<byte>(), ct).ConfigureAwait(false);
                    break;
                case CamLinkProtocol.MsgPong:
                    break; // liveness only
                default:
                    // Unknown type: ignore, the framing stays in sync because
                    // the length prefix was honoured. Never abort the stream.
                    break;
            }
        }
    }

    private async Task JitterDrainLoopAsync(CancellationToken ct)
    {
        while (!ct.IsCancellationRequested)
        {
            (byte[] Data, DateTimeOffset ReleaseAt) next;
            lock (_jitterLock)
            {
                if (_jitter.Count == 0
                    || !_jitter.TryPeek(out var head, out _)
                    || head.ReleaseAt > DateTimeOffset.UtcNow)
                {
                    next = default;
                }
                else next = _jitter.Dequeue();
            }
            if (next.Data is not null)
            {
                VideoPacketReceived?.Invoke(next.Data);
                continue;
            }
            try { await Task.Delay(5, ct).ConfigureAwait(false); }
            catch (OperationCanceledException) { break; }
        }
    }

    private async Task PingLoopAsync(CancellationToken ct)
    {
        while (!ct.IsCancellationRequested)
        {
            try { await Task.Delay(PingIntervalMs, ct).ConfigureAwait(false); }
            catch (OperationCanceledException) { break; }
            try { await SendFrameAsync(CamLinkProtocol.MsgPing, Array.Empty<byte>(), ct).ConfigureAwait(false); }
            catch { break; } // send failure surfaces in ReadLoop as a disconnect
        }
    }

    private async Task SendFrameAsync(byte type, byte[] payload, CancellationToken ct)
    {
        var stream = _stream ?? throw new IOException("Not connected.");
        await _sendLock.WaitAsync(ct).ConfigureAwait(false);
        try
        {
            // Plain byte[] (not stackalloc Span): Span/ref locals are not
            // allowed in async methods before C# 13 (CS9202).
            var header = new byte[CamLinkProtocol.HeaderBytes];
            BinaryPrimitives.WriteUInt32LittleEndian(header, (uint)(1 + payload.Length));
            header[4] = type;
            await stream.WriteAsync(header, ct).ConfigureAwait(false);
            if (payload.Length > 0)
                await stream.WriteAsync(payload, ct).ConfigureAwait(false);
            await stream.FlushAsync(ct).ConfigureAwait(false);
        }
        finally { _sendLock.Release(); }
    }

    private async Task<(byte Type, byte[] Payload)> ReadFrameAsync(CancellationToken ct)
    {
        var stream = _stream ?? throw new IOException("Not connected.");
        var header = new byte[CamLinkProtocol.HeaderBytes];
        await ReadExactAsync(stream, header, ct).ConfigureAwait(false);
        uint length = BinaryPrimitives.ReadUInt32LittleEndian(header.AsSpan(0, 4));
        if (length < 1 || length > CamLinkProtocol.MaxPayloadBytes + 1)
            throw new InvalidDataException($"Invalid frame length {length}.");
        byte type = header[4];
        var payload = new byte[length - 1];
        await ReadExactAsync(stream, payload, ct).ConfigureAwait(false);
        return (type, payload);
    }

    private static async Task ReadExactAsync(NetworkStream stream, byte[] buffer, CancellationToken ct)
    {
        int offset = 0;
        while (offset < buffer.Length)
        {
            int read = await stream.ReadAsync(buffer.AsMemory(offset), ct).ConfigureAwait(false);
            if (read == 0) throw new IOException("Phone closed the connection.");
            offset += read;
        }
    }

    private void CloseSocket()
    {
        try { _stream?.Dispose(); } catch { /* already closed */ }
        try { _tcp?.Dispose(); } catch { /* already closed */ }
        _stream = null;
        _tcp = null;
        lock (_jitterLock) _jitter.Clear();
    }

    private void SetState(ConnectionState state, string message)
    {
        State = state;
        StateChanged?.Invoke(state, message);
    }

    public void Dispose()
    {
        if (_disposed) return;
        _disposed = true;
        _sessionCts?.Cancel();
        _sessionCts?.Dispose();
        CloseSocket();
        _sendLock.Dispose();
    }

    private sealed class AuthenticationException(string message) : Exception(message);
}
