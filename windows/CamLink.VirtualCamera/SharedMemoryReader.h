// CamLink.VirtualCamera / SharedMemoryReader.h
// Reads decoded NV12 frames published by CamLink.exe (FrameHub.cs) from the
// named file mapping Global\CamLinkFrameBuffer. See
// CamLink.Shared/FrameRingBuffer.h for the layout contract.
#pragma once
#include <cstdint>
#include <vector>
#include <windows.h>

namespace CamLink
{
    struct SharedFrame
    {
        uint32_t Width = 0;
        uint32_t Height = 0;
        uint32_t FrameIndex = 0;
        uint64_t Timestamp100ns = 0;
        bool Mirror = false;
        bool FlipVertical = false;
        std::vector<uint8_t> Nv12; // Width*Height*3/2 bytes
    };

    class SharedMemoryReader
    {
    public:
        SharedMemoryReader() = default;
        SharedMemoryReader(const SharedMemoryReader&) = delete;
        SharedMemoryReader& operator=(const SharedMemoryReader&) = delete;
        ~SharedMemoryReader();

        // Open the mapping + frame-ready event. Returns false if CamLink.exe
        // is not running (no writer yet) - the caller then renders black.
        bool Open();
        void Close();
        bool IsOpen() const { return m_view != nullptr; }

        // Copy the newest COMPLETE frame (tearing guard via Sequence).
        // Returns false if no writer, no frame yet, or the frame was torn
        // mid-write (caller retries on the next tick - never blocks).
        bool TryReadLatest(SharedFrame& out);

        // Wait up to timeoutMs for the writer to signal a new frame.
        bool WaitForFrame(DWORD timeoutMs);

    private:
        HANDLE m_mapping = nullptr;
        HANDLE m_frameReady = nullptr;
        volatile void* m_view = nullptr;
    };
}
