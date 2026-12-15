namespace PhoneCamViewer;

using System;
using System.Drawing;
using System.Drawing.Drawing2D;
using System.Drawing.Imaging;
using System.IO.MemoryMappedFiles;

/// <summary>
/// Publishes decoded BGRA frames into the shared memory that the
/// PhoneCamVC DirectShow virtual-camera filter reads from, making the
/// phone appear as a native webcam ("TruePhoneCam Video") to any app.
/// Protocol (must match pcdriver/phonecam_vc.cpp):
///   header @0:  u32 magic 'PCAM', u32 width, u32 height, u32 frameSize,
///               u64 frameIndex @16
///   two slots of MAX_FRAME_BYTES starting @64, indexed by frameIndex &amp; 1.
/// The slot is fully written before frameIndex is published.
/// </summary>
internal sealed class VirtualCameraFeed : IDisposable
{
    private const uint Magic = 0x4D414350; // 'PCAM'
    private const int HeaderSize = 64;
    private const int MaxFrameBytes = 1920 * 1152 * 4;
    private const int MaxW = 1920;
    private const int MaxH = 1152;
    private const string MapName = "Local\\PhoneCamVC";

    private MemoryMappedFile? _mmf;
    private MemoryMappedViewAccessor? _view;
    private byte[] _slot = new byte[MaxFrameBytes];
    private ulong _frameIndex;
    private int _width, _height;

    public bool IsAvailable => _mmf != null;

    public void EnsureCreated()
    {
        if (_mmf != null) return;
        try
        {
            _mmf = MemoryMappedFile.CreateNew(MapName, HeaderSize + 2 * MaxFrameBytes);
        }
        catch (IOException)
        {
            // Leftover mapping from a previous run (or another viewer) - reuse it.
            _mmf = MemoryMappedFile.OpenExisting(MapName);
        }
        _view = _mmf.CreateViewAccessor();
        // Magic so the filter knows the mapping is ours.
        _view.Write(0, Magic);
    }

    /// <summary>Publish one BGRA frame. Single producer expected.</summary>
    public void Publish(byte[] bgra, int width, int height)
    {
        var view = _view;
        if (view == null) return;

        int frameSize = width * height * 4;
        if (frameSize > MaxFrameBytes || width <= 0 || height <= 0) return;

        ulong idx = _frameIndex;
        // Reuse the byte[] when the size matches to avoid churn.
        if (_slot.Length != frameSize) _slot = new byte[frameSize];
        Buffer.BlockCopy(bgra, 0, _slot, 0, frameSize);

        long slotOffset = HeaderSize + (long)(idx & 1) * MaxFrameBytes;

        // Dimensions/magic first, slot contents next, frameIndex last:
        // the filter treats a changed index as "frame ready" and retries
        // when it detects tearing, so this ordering is what matters.
        view.Write(4, (uint)width);
        view.Write(8, (uint)height);
        view.Write(12, (uint)frameSize);
        view.WriteArray(slotOffset, _slot, 0, frameSize);
        view.Write(16, (ulong)(idx + 1));
        _frameIndex = idx + 1;
        _width = width;
        _height = height;
    }

    /// <summary>
    /// Publishes a dark "waiting" frame instead of letting apps freeze on
    /// the last live frame when the phone link drops. Deliberately a
    /// SYMMETRIC graphic with no text: conferencing apps (Discord, Meet...)
    /// mirror the local self-view horizontally, which would render any text
    /// backwards on screen.
    /// </summary>
    public void PublishPlaceholder(int width, int height)
    {
        if (width <= 0 || height <= 0) return;
        width = Math.Min(width, MaxW);
        height = Math.Min(height, MaxH);

        using var bmp = new Bitmap(width, height, PixelFormat.Format32bppArgb);
        using var g = Graphics.FromImage(bmp);
        using (var bg = new SolidBrush(Color.FromArgb(22, 25, 30)))
            g.FillRectangle(bg, 0, 0, width, height);

        g.SmoothingMode = SmoothingMode.AntiAlias;
        float unit = Math.Min(width, height);
        var center = new PointF(width / 2f, height / 2f - unit / 12f);
        float r = unit / 7f;

        // Lens ring + pupil: symmetric, reads as "camera".
        using var ringPen = new Pen(Color.FromArgb(120, 128, 140), unit / 110f);
        g.DrawEllipse(ringPen, center.X - r, center.Y - r, 2 * r, 2 * r);
        using var pupil = new SolidBrush(Color.FromArgb(70, 78, 90));
        float pr = r * 0.42f;
        g.FillEllipse(pupil, center.X - pr, center.Y - pr, 2 * pr, 2 * pr);

        // Three dots underneath: "waiting" (ellipsis is mirror-safe).
        float dotR = unit / 90f, gap = unit / 26f;
        using var dot = new SolidBrush(Color.FromArgb(140, 148, 160));
        float dy = center.Y + r * 1.9f;
        for (int i = -1; i <= 1; i++)
            g.FillEllipse(dot, center.X + i * gap - dotR, dy - dotR, 2 * dotR, 2 * dotR);

        // BGRA rows, top-down - same layout the decoder produces.
        var rect = new Rectangle(0, 0, width, height);
        var data = bmp.LockBits(rect, ImageLockMode.ReadOnly, PixelFormat.Format32bppArgb);
        var bgra = new byte[width * height * 4];
        System.Runtime.InteropServices.Marshal.Copy(data.Scan0, bgra, 0, bgra.Length);
        bmp.UnlockBits(data);
        Publish(bgra, width, height);
    }

    public void Dispose()
    {
        _view?.Dispose();
        _mmf?.Dispose();
        _view = null;
        _mmf = null;
    }
}
