using System;
using System.Diagnostics;
using System.IO;
using System.Text;
using System.Threading;
using System.Threading.Tasks;

namespace PhoneCamViewer;

/// <summary>
/// Decodes the phone's H.264 elementary stream with ffmpeg and hands back raw
/// BGRA frames.
///
/// ffmpeg is spawned as:
///   ffmpeg -hide_banner -loglevel error -fflags nobuffer -flags low_delay
///          -f h264 -i pipe:0 -vf scale=W:H -f rawvideo -pix_fmt bgra pipe:1
///
/// We write the phone's Annex-B bytes into stdin and read exactly W*H*4 bytes
/// per decoded frame out of stdout. The explicit `scale=W:H` guarantees the
/// frame size we read is always right, whatever the phone decides to send.
/// </summary>
public class H264Decoder : IDisposable
{
    private readonly string _ffmpegPath;
    private readonly int _width;
    private readonly int _height;
    private readonly int _frameSize;
    private readonly Action<byte[]> _onFrame;
    private readonly Action<Exception>? _onError;
    private readonly CancellationToken _token;

    private Process? _process;
    private Stream? _stdin;
    private Stream? _stdout;
    private volatile bool _running;
    private readonly int _fps;

    public H264Decoder(
        string ffmpegPath,
        int width,
        int height,
        int fps,
        Action<byte[]> onFrame,
        Action<Exception>? onError,
        CancellationToken token)
    {
        _ffmpegPath = ffmpegPath;
        _width = width;
        _height = height;
        _fps = fps <= 0 ? 30 : fps;
        _frameSize = width * height * 4;   // BGRA
        _onFrame = onFrame;
        _onError = onError;
        _token = token;
    }

    private long _frameCount;

    /// <summary>How many frames ffmpeg has handed us.</summary>
    public long FrameCount => Interlocked.Read(ref _frameCount);

    /// <summary>Stopwatch timestamp of the last decoded frame (0 = none yet).</summary>
    public long LastFrameTicks;

    /// <summary>True if ffmpeg is still producing frames (not stuck/starved).</summary>
    public bool IsFresh(TimeSpan maxAge) =>
        LastFrameTicks != 0 &&
        (Stopwatch.GetTimestamp() - Volatile.Read(ref LastFrameTicks)) <=
            maxAge.TotalSeconds * Stopwatch.Frequency;

    public int Width => _width;
    public int Height => _height;

    public void Start()
    {
        // The raw H.264 demuxer has no timestamps in the stream, so it guesses
        // 25 fps by default. If the phone streams at a different rate, ffmpeg's
        // constant-frame-rate sync duplicates and drops frames - which shows up
        // as a frozen picture that stutters. Tell it the real rate.
        //
        // -fps_mode passthrough then stops ffmpeg from inventing frames at all.
        var args =
            "-hide_banner -loglevel error " +
            "-fflags nobuffer -avioflags direct " +
            // Skip stream probing: with a bare H.264 elementary stream ffmpeg
            // otherwise buffers ~1s of input analysing it, which is pure added
            // latency on top of the network.
            // Low-latency decode: AV_CODEC_FLAG_LOW_DELAY forces zero-delay
            // decoding (no frame-reorder buffer, no frame-threading pipeline).
            // Also keeps decoding single-threaded: one core handles 1080p30
            // fine, which halves CPU use vs the default thread pool.
            "-threads 1 -flags low_delay " +
            "-probesize 32 -analyzeduration 0 " +
            // Low-latency decode: by default ffmpeg's h264 decoder uses
            // frame-level multithreading with one in-flight frame per thread,
            // which queues ~core-count frames (~700ms on a modern desktop)
            // before a single frame comes out. AV_CODEC_FLAG_LOW_DELAY forces
            // single-threaded, zero-delay decoding.
            "-threads 1 -flags low_delay " +
            $"-r {_fps} " +
            "-f h264 -i pipe:0 " +
            "-fps_mode passthrough " +
            $"-vf scale={_width}:{_height} " +
            "-f rawvideo -pix_fmt bgra pipe:1";

        var psi = new ProcessStartInfo
        {
            FileName = _ffmpegPath,
            Arguments = args,
            RedirectStandardInput = true,
            RedirectStandardOutput = true,
            RedirectStandardError = true,
            UseShellExecute = false,
            CreateNoWindow = true,
        };

        _process = Process.Start(psi)
            ?? throw new InvalidOperationException("Could not start ffmpeg");
        _stdin = _process.StandardInput.BaseStream;
        _stdout = _process.StandardOutput.BaseStream;
        _running = true;

        _ = Task.Run(() => ReadFramesAsync());
        _ = Task.Run(() => ReadStderrAsync());
    }

    /// <summary>Feed raw H.264 bytes from the phone into the decoder.</summary>
    public void Write(byte[] data, int offset, int count)
    {
        try
        {
            var stdin = _stdin;
            if (stdin == null) return;
            stdin.Write(data, offset, count);
            stdin.Flush();
        }
        catch
        {
            // ffmpeg died - the stderr reader will surface the reason.
        }
    }

    private async Task ReadFramesAsync()
    {
        var buffer = new byte[_frameSize];
        try
        {
            while (_running && !_token.IsCancellationRequested)
            {
                var stdout = _stdout!;
                int read = 0;
                while (read < _frameSize)
                {
                    int n = await stdout.ReadAsync(buffer.AsMemory(read, _frameSize - read), _token);
                    if (n <= 0) throw new IOException("ffmpeg closed its output");
                    read += n;
                }

                // The callback copies the pixels out synchronously and does
                // NOT retain this array — it is reused for the next frame.
                // (No per-frame allocation: this was 36 MB/s of GC churn.)
                Interlocked.Increment(ref _frameCount);
                LastFrameTicks = Stopwatch.GetTimestamp();
                _onFrame(buffer);
            }
        }
        catch (OperationCanceledException)
        {
            // Normal shutdown.
        }
        catch (Exception ex)
        {
            _onError?.Invoke(ex);
        }
    }

    private async Task ReadStderrAsync()
    {
        try
        {
            var error = _process!.StandardError;
            var sb = new StringBuilder();
            while (_running && !_token.IsCancellationRequested)
            {
                var line = await error.ReadLineAsync();
                if (line == null) break;
                if (line.Length > 0)
                {
                    sb.Clear();
                    sb.AppendLine(line);
                    _onError?.Invoke(new IOException(line.Trim()));
                }
            }
        }
        catch
        {
            // Process went away.
        }
    }

    public void Dispose()
    {
        _running = false;
        try { _stdin?.Close(); } catch { }
        try { _process?.Kill(); } catch { }
        try { _process?.Dispose(); } catch { }
        _stdin = null;
        _stdout = null;
        _process = null;
    }
}
