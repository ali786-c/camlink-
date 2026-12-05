// CamLink.VirtualCamera / SharedMemoryReader.cpp
#include "SharedMemoryReader.h"
#include "../CamLink.Shared/FrameRingBuffer.h"
#include <cstring>

namespace CamLink
{
    SharedMemoryReader::~SharedMemoryReader() { Close(); }

    bool SharedMemoryReader::Open()
    {
        if (IsOpen()) return true;
        m_mapping = OpenFileMappingA(FILE_MAP_READ, FALSE, kSharedMemoryName);
        if (!m_mapping) return false;
        m_view = MapViewOfFile(m_mapping, FILE_MAP_READ, 0, 0, kMappingBytes);
        if (!m_view)
        {
            CloseHandle(m_mapping);
            m_mapping = nullptr;
            return false;
        }
        m_frameReady = OpenEventA(SYNCHRONIZE, FALSE, kFrameReadyEventName);
        // The event is optional: if it cannot be opened, WaitForFrame falls
        // back to polling (see below). A missing event is not a failure.
        return true;
    }

    void SharedMemoryReader::Close()
    {
        if (m_view) { UnmapViewOfFile(const_cast<void*>(m_view)); m_view = nullptr; }
        if (m_mapping) { CloseHandle(m_mapping); m_mapping = nullptr; }
        if (m_frameReady) { CloseHandle(m_frameReady); m_frameReady = nullptr; }
    }

    bool SharedMemoryReader::WaitForFrame(DWORD timeoutMs)
    {
        if (!m_frameReady) { Sleep(timeoutMs); return true; } // polling fallback
        return WaitForSingleObject(m_frameReady, timeoutMs) != WAIT_TIMEOUT;
    }

    bool SharedMemoryReader::TryReadLatest(SharedFrame& out)
    {
        if (!m_view) return false;
        auto* header = static_cast<volatile FrameBufferHeader*>(const_cast<void*>(m_view));
        if (header->Magic != kFrameBufferMagic || header->Version != kFrameBufferVersion) return false;
        if (header->WriterPid == 0 || header->FrameIndex == 0) return false;
        uint32_t width = header->Width, height = header->Height;
        if (width == 0 || height == 0 || width > kMaxFrameWidth || height > kMaxFrameHeight) return false;
        uint32_t bytes = Nv12BytesFor(width, height);
        if (header->PayloadBytes < bytes) return false;

        // Tearing guard: Sequence is odd while the writer is mid-frame.
        uint32_t seqBefore = header->Sequence;
        if (seqBefore & 1) return false;
        const uint8_t* payload = static_cast<const uint8_t*>(const_cast<void*>(m_view)) + kHeaderBytes;
        std::vector<uint8_t> copy(payload, payload + bytes);
        // Re-read the header AFTER the copy: if anything changed, the frame
        // was overwritten while we copied it - drop it, take the next one.
        if (header->Sequence != seqBefore || header->FrameIndex == 0) return false;
        if (header->Width != width || header->Height != height) return false;

        out.Width = width;
        out.Height = height;
        out.FrameIndex = header->FrameIndex;
        out.Timestamp100ns = header->Timestamp100ns;
        out.Mirror = (header->TransformFlags & 1) != 0;
        out.FlipVertical = (header->TransformFlags & 2) != 0;
        out.Nv12 = std::move(copy);
        return true;
    }
}
