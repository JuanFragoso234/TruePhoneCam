using System;
using System.IO;

namespace PhoneCamViewer;

/// <summary>
/// Finds ffmpeg.exe. We do not bundle it (it is a large binary and its
/// licence terms are easier to respect when the user supplies it), so we
/// look for it in the usual places and tell the user exactly where to drop it
/// if we cannot find it.
/// </summary>
public static class FfmpegLocator
{
    public static string? Find()
    {
        // 1. Next to the executable (the recommended place).
        var baseDir = AppContext.BaseDirectory;
        var local = Path.Combine(baseDir, "ffmpeg.exe");
        if (File.Exists(local)) return local;

        // 2. A "ffmpeg\bin" folder next to the executable.
        var nested = Path.Combine(baseDir, "ffmpeg", "bin", "ffmpeg.exe");
        if (File.Exists(nested)) return nested;

        // 3. On PATH.
        var path = Environment.GetEnvironmentVariable("PATH");
        if (!string.IsNullOrEmpty(path))
        {
            foreach (var dir in path.Split(Path.PathSeparator))
            {
                try
                {
                    var exe = Path.Combine(dir.Trim(), "ffmpeg.exe");
                    if (File.Exists(exe)) return exe;
                }
                catch { /* malformed PATH entry */ }
            }
        }

        // 4. Common install locations.
        var candidates = new[]
        {
            @"C:\ffmpeg\bin\ffmpeg.exe",
            @"C:\ffmpeg\ffmpeg.exe",
            @"C:\Program Files\ffmpeg\bin\ffmpeg.exe",
            Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
                "Microsoft", "WinGet", "Links", "ffmpeg.exe"),
            Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.ApplicationData),
                "Microsoft", "WinGet", "Links", "ffmpeg.exe"),
        };
        foreach (var c in candidates)
        {
            if (File.Exists(c)) return c;
        }

        return null;
    }

    public static string ExpectedPath => Path.Combine(AppContext.BaseDirectory, "ffmpeg.exe");
}
