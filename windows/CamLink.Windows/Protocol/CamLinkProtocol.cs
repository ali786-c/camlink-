using System.Text.Json;
using System.Text.Json.Serialization;

namespace CamLink.Windows.Protocol;

/// <summary>
/// CamLink Local Protocol v1 - shared by the Android app and this Windows app.
/// Transport: TCP, port 19377, local network only, no TLS (LAN trust model),
/// token auth per pairing. See ARCHITECTURE-Win11-Independent.md section 3.
///
/// Wire framing (video + control share ONE TCP connection):
///   [4 bytes LE uint32 payloadLength][1 byte messageType][payload bytes]
///   payloadLength = 1 (type byte) + payload bytes, max 16 MiB.
///   Video payloads are H.264 Annex B NAL units (SPS/PPS on connect, then
///   slices). A payload may contain several NALs; the decoder scans for
///   00 00 00 01 / 00 00 01 start codes, it does not assume one NAL per packet.
///   Control payloads are UTF-8 JSON (see ControlMessage).
/// </summary>
public static class CamLinkProtocol
{
    public const int Port = 19377;
    public const string MdnsServiceType = "_camlink._tcp";
    public const int MaxPayloadBytes = 16 * 1024 * 1024;
    public const int HeaderBytes = 5; // 4 length + 1 type

    public const byte MsgVideo = 0x01;
    public const byte MsgControl = 0x02;
    public const byte MsgAuth = 0x03;
    public const byte MsgAuthOk = 0x04;
    public const byte MsgAuthFailed = 0x05;
    public const byte MsgPing = 0x06;
    public const byte MsgPong = 0x07;
    public const byte MsgKeyframeRequest = 0x08;

    private static readonly JsonSerializerOptions JsonOptions = new()
    {
        PropertyNamingPolicy = JsonNamingPolicy.CamelCase,
        DefaultIgnoreCondition = JsonIgnoreCondition.WhenWritingNull,
    };

    public static byte[] EncodeControl(ControlMessage msg) =>
        JsonSerializer.SerializeToUtf8Bytes(msg, JsonOptions);

    public static ControlMessage? DecodeControl(byte[] json) =>
        JsonSerializer.Deserialize<ControlMessage>(json, JsonOptions);

    public static string EncodeControlJson(ControlMessage msg) =>
        JsonSerializer.Serialize(msg, JsonOptions);
}

/// <summary>JSON control message, both directions. Only set the fields the command needs.</summary>
public sealed class ControlMessage
{
    [JsonPropertyName("cmd")]
    public string Command { get; set; } = "";

    // switch_camera | flash | zoom | focus | resolution | bitrate | keyframe | hello | status
    [JsonPropertyName("camera")]
    public string? Camera { get; set; } // "front" | "back"

    [JsonPropertyName("flash")]
    public bool? Flash { get; set; }

    [JsonPropertyName("zoom")]
    public float? Zoom { get; set; } // 1.0 - maxZoom reported in hello

    [JsonPropertyName("focusX")]
    public float? FocusX { get; set; } // 0..1

    [JsonPropertyName("focusY")]
    public float? FocusY { get; set; } // 0..1

    [JsonPropertyName("width")]
    public int? Width { get; set; }

    [JsonPropertyName("height")]
    public int? Height { get; set; }

    [JsonPropertyName("fps")]
    public int? Fps { get; set; }

    [JsonPropertyName("bitrateKbps")]
    public int? BitrateKbps { get; set; }

    // Sent with cmd "audio_mute" (Phase 2: phone mutes its Opus mic stream).
    [JsonPropertyName("muted")]
    public bool? Muted { get; set; }

    // Sent by the phone in its "hello" after auth.
    [JsonPropertyName("model")]
    public string? Model { get; set; }

    [JsonPropertyName("maxZoom")]
    public float? MaxZoom { get; set; }

    [JsonPropertyName("hasFlash")]
    public bool? HasFlash { get; set; }

    [JsonPropertyName("error")]
    public string? Error { get; set; }
}
