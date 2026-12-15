using System;
using System.Diagnostics;
using System.IO;
using System.Threading.Tasks;

namespace PhoneCamViewer;

/// <summary>
/// USB connection mode, the same way DroidCam does it: `adb forward` tunnels
/// a PC-side TCP port through the USB cable to the same port on the phone.
/// The phone app needs no changes — USB debugging must be enabled.
/// </summary>
public static class UsbTunnel
{
    /// <summary>Path of the adb.exe we found, null if none.</summary>
    public static string? AdbPath { get; private set; }

    public static string LocateAdb()
    {
        var candidates = new[]
        {
            // Android Studio / SDK standard locations.
            Path.Combine(
                Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
                "Android", "Sdk", "platform-tools", "adb.exe"),
            @"C:\Android\platform-tools\adb.exe",
            @"C:\adb\platform-tools\adb.exe",
            @"C:\Program Files (x86)\Android\android-sdk\platform-tools\adb.exe",
        };

        foreach (var path in candidates)
        {
            if (File.Exists(path)) { AdbPath = path; return path; }
        }

        // Anything on PATH.
        var pathEnv = Environment.GetEnvironmentVariable("PATH") ?? "";
        foreach (var dir in pathEnv.Split(';', StringSplitOptions.RemoveEmptyEntries))
        {
            try
            {
                var p = Path.Combine(dir.Trim(), "adb.exe");
                if (File.Exists(p)) { AdbPath = p; return p; }
            }
            catch { /* malformed PATH entry */ }
        }

        return "";
    }

    /// <summary>Lists connected device serials (USB + emulator state only).</summary>
    public static async Task<string[]> ListDevicesAsync()
    {
        var outp = await RunAsync($"devices", timeoutMs: 8000);
        if (outp == null) return Array.Empty<string>();

        var serials = new System.Collections.Generic.List<string>();
        foreach (var raw in outp.Split('\n'))
        {
            var line = raw.Trim();
            // "SERIAL\tdevice" — skip the header and unauthorized/offline ones.
            if (line.EndsWith("device", StringComparison.Ordinal) && !line.StartsWith("List"))
            {
                serials.Add(line.Split('\t')[0]);
            }
        }
        return serials.ToArray();
    }

    /// <summary>
    /// Forwards a PC-side TCP port to the same port on the device.
    /// Pass a serial when more than one device is attached.
    /// </summary>
    public static async Task<bool> ForwardAsync(int port, string? serial)
    {
        var target = string.IsNullOrWhiteSpace(serial) ? "" : $"-s {serial} ";
        var outp = await RunAsync($"{target}forward tcp:{port} tcp:{port}", timeoutMs: 8000);
        return outp != null;
    }

    /// <summary>Best-effort removal of one forward rule.</summary>
    public static async Task RemoveForwardAsync(int port, string? serial)
    {
        var target = string.IsNullOrWhiteSpace(serial) ? "" : $"-s {serial} ";
        await RunAsync($"{target}forward --remove tcp:{port}", timeoutMs: 4000);
    }

    private static async Task<string?> RunAsync(string args, int timeoutMs)
    {
        var adb = AdbPath ?? LocateAdb();
        if (adb.Length == 0 || !File.Exists(adb)) return null;

        // adb commands are quick; run them on a worker thread and block with
        // a timeout — far simpler than juggling async process streams.
        return await Task.Run(() =>
        {
            try
            {
                var psi = new ProcessStartInfo
                {
                    FileName = adb,
                    Arguments = args,
                    RedirectStandardOutput = true,
                    RedirectStandardError = true,
                    UseShellExecute = false,
                    CreateNoWindow = true,
                };
                using var process = Process.Start(psi);
                if (process == null) return null;

                var stdout = process.StandardOutput.ReadToEnd();
                if (!process.WaitForExit(timeoutMs))
                {
                    try { process.Kill(); } catch { }
                    return null;
                }
                if (process.ExitCode != 0) return null;
                return stdout;
            }
            catch
            {
                return null;
            }
        });
    }
}
