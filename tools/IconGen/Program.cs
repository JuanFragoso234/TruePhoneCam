// Generates icon assets for TruePhoneCam (Android + Windows) from one source PNG.
//   - trims the transparent margin first, so the artwork fills each canvas
//   - keeps the artwork's aspect ratio (it is a tall phone glyph)
//   - adds a little breathing room, matching Android launcher conventions
using System;
using System.Drawing;
using System.Drawing.Drawing2D;
using System.Drawing.Imaging;
using System.IO;

static class IconGen
{
    /// <summary>
    /// Source art may arrive already transparent, or flattened onto a white
    /// canvas. In the latter case the white must be removed or the icon gets a
    /// white box behind the glyph.
    ///
    /// Only white that is CONNECTED TO THE BORDER is background: a flood fill
    /// runs inward from the edges. A light fill inside the artwork (the phone
    /// body, say) is enclosed by the outline and is left alone, so this never
    /// hollows out the drawing.
    /// </summary>
    static Bitmap KeyOutWhite(Bitmap src)
    {
        int w = src.Width, h = src.Height;
        var px = new byte[w * h * 4];
        var data = src.LockBits(new Rectangle(0, 0, w, h), ImageLockMode.ReadOnly, PixelFormat.Format32bppArgb);
        System.Runtime.InteropServices.Marshal.Copy(data.Scan0, px, 0, px.Length);
        src.UnlockBits(data);

        bool Light(int i) =>
            px[i + 3] > 8 && px[i + 2] > 232 && px[i + 1] > 232 && px[i] > 232;

        // A flattened-on-white source has an OPAQUE light border. A source
        // that is already transparent has no light pixels on the border at
        // all - that must not be mistaken for "white", or the flood fill
        // would run straight through the artwork.
        int opaqueLight = 0, samples = 0;
        for (int x = 0; x < w; x += 2)
            foreach (int y in new[] { 0, h - 1 })
            {
                samples++;
                if (Light((y * w + x) * 4)) opaqueLight++;
            }
        if (opaqueLight < samples * 0.9) return src;   // already transparent: keep as-is

        Console.WriteLine("  source is flattened on white -> flood-filling background");

        var seen = new bool[w * h];
        var stack = new System.Collections.Generic.Stack<int>();
        for (int x = 0; x < w; x++) { stack.Push(x); stack.Push((h - 1) * w + x); }
        for (int y = 0; y < h; y++) { stack.Push(y * w); stack.Push(y * w + w - 1); }

        while (stack.Count > 0)
        {
            int p = stack.Pop();
            if (seen[p]) continue;
            seen[p] = true;
            int i = p * 4;
            if (!Light(i)) continue;         // hit the artwork: stop
            px[i + 3] = 0;                   // background -> transparent
            int x = p % w, y = p / w;
            if (x > 0) stack.Push(p - 1);
            if (x < w - 1) stack.Push(p + 1);
            if (y > 0) stack.Push(p - w);
            if (y < h - 1) stack.Push(p + w);
        }

        // Feather the new edges: a light pixel touching the removed background
        // is anti-aliasing, so soften it instead of leaving a hard stair step.
        for (int y = 0; y < h; y++)
            for (int x = 0; x < w; x++)
            {
                int i = (y * w + x) * 4;
                if (px[i + 3] == 0 || !Light(i)) continue;
                bool edge = false;
                for (int dy = -1; dy <= 1 && !edge; dy++)
                    for (int dx = -1; dx <= 1; dx++)
                    {
                        int nx = x + dx, ny = y + dy;
                        if (nx < 0 || ny < 0 || nx >= w || ny >= h) continue;
                        if (px[(ny * w + nx) * 4 + 3] == 0) { edge = true; break; }
                    }
                if (edge)
                {
                    int lum = (px[i] + px[i + 1] + px[i + 2]) / 3;
                    px[i + 3] = (byte)Math.Min(px[i + 3], 70 + (255 - lum));
                }
            }

        // Near-white interior fills (a phone body, say) are darkened after
        // scaling instead - see Render - so premultiplied edge alpha from the
        // resample cannot be mistaken for a background fill.

        var outBmp = new Bitmap(w, h, PixelFormat.Format32bppArgb);
        var dst = outBmp.LockBits(new Rectangle(0, 0, w, h), ImageLockMode.WriteOnly, PixelFormat.Format32bppArgb);
        System.Runtime.InteropServices.Marshal.Copy(px, 0, dst.Scan0, px.Length);
        outBmp.UnlockBits(dst);
        src.Dispose();
        return outBmp;
    }

    static Bitmap LoadTrimmed(string path, out Rectangle content)
    {
        using var raw = new Bitmap(Image.FromFile(path));
        var src = KeyOutWhite(raw);
        int minX = src.Width, minY = src.Height, maxX = -1, maxY = -1;
        for (int y = 0; y < src.Height; y++)
            for (int x = 0; x < src.Width; x++)
                if (src.GetPixel(x, y).A > 8)
                {
                    if (x < minX) minX = x;
                    if (y < minY) minY = y;
                    if (x > maxX) maxX = x;
                    if (y > maxY) maxY = y;
                }
        content = Rectangle.FromLTRB(minX, minY, maxX + 1, maxY + 1);
        return new Bitmap(src);
    }

    /// <summary>Renders the artwork into a square canvas of the given size.</summary>
    static Bitmap Render(Bitmap trimmed, Rectangle content, int size, double fill, Color? bg)
    {
        var bmp = new Bitmap(size, size, PixelFormat.Format32bppArgb);
        using var g = Graphics.FromImage(bmp);
        g.SmoothingMode = SmoothingMode.HighQuality;
        g.InterpolationMode = InterpolationMode.HighQualityBicubic;
        g.PixelOffsetMode = PixelOffsetMode.HighQuality;
        g.CompositingQuality = CompositingQuality.HighQuality;
        g.Clear(bg ?? Color.Transparent);

        double scale = (size * fill) / Math.Max(content.Width, content.Height);
        int w = Math.Max(1, (int)Math.Round(content.Width * scale));
        int h = Math.Max(1, (int)Math.Round(content.Height * scale));
        int x = (size - w) / 2;
        int y = (size - h) / 2;

        var ia = new ImageAttributes();
        // NOTE: deliberately no contrast/levels matrix here. Boosting contrast
        // clamps pale artwork fills (e.g. a #F1FAFF phone body) to pure white,
        // which is then indistinguishable from a white background.
        g.DrawImage(trimmed, new Rectangle(x, y, w, h),
            content.X, content.Y, content.Width, content.Height,
            GraphicsUnit.Pixel, ia);
        ia.Dispose();

        // The artwork's phone body is a very pale blue-white (#F1FAFF). Left
        // as-is it disappears against a dark taskbar/wallpaper, so pull only
        // those near-white FILLED pixels down to a soft grey. Done on the
        // rendered bitmap (not premultiplied source) so edge alpha is intact.
        for (int py = 0; py < size; py++)
            for (int px2 = 0; px2 < size; px2++)
            {
                var c = bmp.GetPixel(px2, py);
                if (c.A < 250) continue;              // skip anti-aliased edges
                int lum = (c.R + c.G + c.B) / 3;
                if (lum < 226) continue;              // already dark enough
                double k = 232.0 / lum;
                bmp.SetPixel(px2, py, Color.FromArgb(c.A,
                    Math.Min(255, (int)(c.R * k)),
                    Math.Min(255, (int)(c.G * k)),
                    Math.Min(255, (int)(c.B * k))));
            }
        return bmp;
    }

    static void Save(Bitmap b, string path)
    {
        Directory.CreateDirectory(Path.GetDirectoryName(path)!);
        b.Save(path, ImageFormat.Png);
        Console.WriteLine($"  {path}  {b.Width}x{b.Height}");
    }

    /// <summary>Multi-resolution Windows .ico (PNG-compressed entries, Vista+).</summary>
    static void SaveIco(string path, params int[] sizes)
    {
        var pngs = new System.Collections.Generic.List<byte[]>();
        var metas = new System.Collections.Generic.List<Bitmap>();
        foreach (var s in sizes)
        {
            var b = Render(_trimmed!, _content, s, 0.86, null);
            metas.Add(b);
            using var ms = new MemoryStream();
            b.Save(ms, ImageFormat.Png);
            pngs.Add(ms.ToArray());
        }

        using var fs = File.Create(path);
        using var w = new BinaryWriter(fs);
        w.Write((ushort)0);            // reserved
        w.Write((ushort)1);            // type: icon
        w.Write((ushort)sizes.Length); // image count
        int offset = 6 + 16 * sizes.Length;
        for (int i = 0; i < sizes.Length; i++)
        {
            int s = sizes[i];
            w.Write((byte)(s >= 256 ? 0 : s));  // width  (0 == 256)
            w.Write((byte)(s >= 256 ? 0 : s));  // height
            w.Write((byte)0);                    // palette
            w.Write((byte)0);                    // reserved
            w.Write((ushort)1);                  // planes
            w.Write((ushort)32);                 // bpp
            w.Write(pngs[i].Length);
            w.Write(offset);
            offset += pngs[i].Length;
        }
        foreach (var p in pngs) w.Write(p);
        foreach (var m in metas) m.Dispose();
        Console.WriteLine($"  {path}  ({string.Join(",", sizes)})");
    }

    static Bitmap? _trimmed;
    static Rectangle _content;

    static void Main(string[] args)
    {
        string srcPath = args[0], root = args[1];
        _trimmed = LoadTrimmed(srcPath, out _content);
        Console.WriteLine($"source content: {_content.Width}x{_content.Height} at ({_content.X},{_content.Y})");

        // ---- Android: legacy launcher icons per density ----
        string res = Path.Combine(root, "app", "src", "main", "res");
        var densities = new (string dir, int size)[]
        {
            ("mipmap-mdpi", 48), ("mipmap-hdpi", 72), ("mipmap-xhdpi", 96),
            ("mipmap-xxhdpi", 144), ("mipmap-xxxhdpi", 192),
        };
        foreach (var (dir, size) in densities)
        {
            using var b = Render(_trimmed, _content, size, 0.92, null);
            Save(b, Path.Combine(res, dir, "ic_launcher.png"));
            using var r = Render(_trimmed, _content, size, 0.74, null);
            Save(r, Path.Combine(res, dir, "ic_launcher_round.png"));
        }

        // ---- Android: adaptive icon (API 26+) - a white plate keeps the navy
        //      glyph visible on any wallpaper. Art sits in the 66% safe zone.
        int fg = 432;           // 108dp @ xxxhdpi
        foreach (var (dir, size) in densities)
        {
            int sz = (int)Math.Round(size * 108.0 / 48.0);
            using var art = Render(_trimmed, _content, sz, 0.52, null);
            Save(art, Path.Combine(res, dir, "ic_launcher_foreground.png"));
            using var plate = new Bitmap(sz, sz, PixelFormat.Format32bppArgb);
            using (var g = Graphics.FromImage(plate)) g.Clear(Color.White);
            Save(plate, Path.Combine(res, dir, "ic_launcher_background.png"));
        }
        _ = fg;

        // ---- Windows: window icon + exe icon ----
        SaveIco(Path.Combine(root, "desktop", "app.ico"), 16, 24, 32, 48, 64, 128, 256);
        using (var b = Render(_trimmed, _content, 256, 0.86, null))
            Save(b, Path.Combine(root, "desktop", "app.png"));

        _trimmed.Dispose();
        Console.WriteLine("done");
    }
}
