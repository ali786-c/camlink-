// CamLink.Shared / FrameRingBuffer.h
// ---------------------------------------------------------------------------
// Shared-memory frame transport between the two halves of CamLink Windows.
//
// WHY SHARED MEMORY (read this before changing it):
//   The virtual-camera media source (CamLink.VirtualCamera.dll) is a COM DLL
//   loaded by the Windows Frame Server service (FrameServer /
//   FrameServerMonitor, running as Local Service / Local System) inside
//   *other* processes - Zoom, Chrome, the Camera app. It is NOT loaded
//   inside CamLink.exe, so the WPF app cannot hand it frames by a method
//   call, a .NET event, or an in-process queue.
//
//   The only reliable bridge is a named file mapping both sides can open:
//     name:  Global\CamLinkFrameBuffer
//     writer: CamLink.exe (FrameHub.cs) - publishes the newest decoded NV12
//     reader: CamLink.VirtualCamera.dll (SharedMemoryReader.cpp) - the media
//             source pulls the newest frame whenever a consumer asks for a
//             sample, and converts it to the negotiated media type.
//
//   The same pattern is used by Microsoft's VirtualCamera sample (RPC) and
//   by smourier's VCamSample (shared ring buffer). This file is the single
//   source of truth for the layout; FrameHub.cs mirrors it byte for byte.
//   Do NOT change field order, sizes, or the magic without changing both.
//
// Layout (all little-endian, 64-byte aligned header, single writer):
//   Header (64 bytes) + one NV12 frame slot, max 1920x1080.
//   NV12 size for W x H = W*H (Y plane) + W*H/2 (interleaved UV plane).
//   1920x1080 -> 3,110,400 bytes. Total mapping = 64 + 3,110,400 bytes.
//   The writer never resizes the mapping; a resolution change only rewrites
//   the header fields. The reader re-reads Width/Height/Stride per frame.
// ---------------------------------------------------------------------------
#pragma once
#include <cstdint>

namespace CamLink
{
    inline constexpr const char* kSharedMemoryName = "Global\\CamLinkFrameBuffer";
    inline constexpr const char* kFrameReadyEventName = "Global\\CamLinkFrameReady";
    inline constexpr const char* kWriterAliveEventName = "Global\\CamLinkWriterAlive";
    inline constexpr uint32_t kFrameBufferMagic = 0x434C4E4B; // 'CLNK'
    inline constexpr uint32_t kFrameBufferVersion = 1;
    inline constexpr uint32_t kMaxFrameWidth = 1920;
    inline constexpr uint32_t kMaxFrameHeight = 1080;
    inline constexpr uint32_t kMaxNv12Bytes = kMaxFrameWidth * kMaxFrameHeight * 3 / 2; // 3,110,400
    inline constexpr uint32_t kHeaderBytes = 64;
    inline constexpr uint32_t kMappingBytes = kHeaderBytes + kMaxNv12Bytes;

    // Written by CamLink.exe only. The reader treats every field as volatile:
    // it snapshots Sequence, then reads the payload, then re-checks Sequence.
    // If the two snapshots differ, the frame was overwritten mid-read and
    // the reader retries with the next frame (tearing guard).
    struct FrameBufferHeader
    {
        uint32_t Magic;          // 0: must be kFrameBufferMagic
        uint32_t Version;        // 4: must be kFrameBufferVersion
        uint32_t Width;          // 8: frame width in pixels (e.g. 1280)
        uint32_t Height;         // 12: frame height in pixels (e.g. 720)
        uint32_t Stride;         // 16: Y-plane stride in bytes (= Width, no padding)
        uint32_t FrameIndex;     // 20: increments per published frame
        uint64_t Timestamp100ns; // 24: MF presentation time (100ns units)
        uint32_t PayloadBytes;   // 32: NV12 bytes actually written
        uint32_t Sequence;       // 36: increments BEFORE and AFTER each write (odd = writing)
        uint32_t WriterPid;      // 40: PID of CamLink.exe, 0 = no writer
        uint32_t TransformFlags; // 44: bit 0 = mirror horizontal, bit 1 = flip vertical (PC-side, applies to virtual-camera feed)
        uint32_t Reserved2;      // 48
        uint32_t Reserved3;      // 52
        uint32_t Reserved4;      // 56
        uint32_t Reserved5;      // 60
    };
    static_assert(sizeof(FrameBufferHeader) == kHeaderBytes, "FrameBufferHeader must be 64 bytes");

    inline uint32_t Nv12BytesFor(uint32_t width, uint32_t height)
    {
        return width * height * 3 / 2;
    }
}
