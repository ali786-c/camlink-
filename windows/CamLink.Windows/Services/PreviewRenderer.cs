using System.Windows;
using System.Windows.Media;
using System.Windows.Media.Imaging;

namespace CamLink.Windows.Services;

/// <summary>
/// NV12 -&gt; BGRA32 software conversion for the WPF preview (WriteableBitmap).
/// The virtual-camera path does NOT use this class - the media source reads
/// NV12 straight from shared memory. Preview-only, so a straightforward
/// integer conversion is fast enough at 720p30 on any modern CPU
/// (~1.4M pixels, one pass, no allocations per frame beyond the target
/// buffer, which is reused).
///
/// Conversion (BT.601 limited range, the range Media Foundation NV12 uses):
///   R = 1.164*(Y-16) + 1.596*(V-128)
///   G = 1.164*(Y-16) - 0.813*(V-128) - 0.391*(U-128)
///   B = 1.164*(Y-16) + 2.018*(U-128)
/// implemented with fixed-point integers (x1024) and clamped to 0..255.
/// Mirror is applied here (horizontal flip) when the user enables it; the
/// virtual-camera feed is NOT mirrored by this class - mirroring for Zoom
/// is done in the native media source from the same shared frame.
/// </summary>
public sealed class PreviewRenderer
{
    private WriteableBitmap? _bitmap;
    private int _width;
    private int _height;
    private readonly byte[] _bgra = new byte[1920 * 1080 * 4];

    public bool Mirror { get; set; }
    public bool FlipVertical { get; set; }

    public WriteableBitmap? Bitmap => _bitmap;

    /// <summary>Render one NV12 frame. Must be called on the UI thread (WriteableBitmap rule).</summary>
    public void Render(byte[] nv12, int width, int height)
    {
        if (width <= 0 || height <= 0 || nv12.Length < width * height * 3 / 2) return;
        if (_bitmap is null || _width != width || _height != height)
        {
            _width = width;
            _height = height;
            _bitmap = new WriteableBitmap(width, height, 96, 96, PixelFormats.Bgra32, null);
        }
        int ySize = width * height;
        int uvBase = ySize;
        for (int y = 0; y < height; y++)
        {
            int srcY = FlipVertical ? height - 1 - y : y;
            int uvRow = (srcY / 2) * width;
            for (int x = 0; x < width; x++)
            {
                int srcX = Mirror ? width - 1 - x : x;
                int yVal = nv12[srcY * width + srcX];
                int uvIndex = uvBase + uvRow + (srcX & ~1);
                int u = nv12[uvIndex] - 128;
                int v = nv12[uvIndex + 1] - 128;
                int c = (yVal - 16) * 1192; // 1.164 * 1024
                int r = (c + 1634 * v) >> 10;
                int g = (c - 833 * v - 400 * u) >> 10;
                int b = (c + 2066 * u) >> 10;
                int dst = (y * width + x) * 4;
                _bgra[dst] = (byte)Math.Clamp(b, 0, 255);
                _bgra[dst + 1] = (byte)Math.Clamp(g, 0, 255);
                _bgra[dst + 2] = (byte)Math.Clamp(r, 0, 255);
                _bgra[dst + 3] = 255;
            }
        }
        _bitmap.WritePixels(new Int32Rect(0, 0, width, height), _bgra, width * 4, 0);
    }
}
