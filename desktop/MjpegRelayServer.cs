using System;
using System.IO;
using System.Net;
using System.Net.Sockets;
using System.Text;
using System.Threading;
using System.Threading.Tasks;

namespace PhoneCamViewer;

/// <summary>
/// Republishes the decoded frames on localhost as an MJPEG stream so that
/// OBS (or anything else that speaks MJPEG over HTTP) can consume it.
///
/// This is what feeds "OBS Virtual Camera": OBS adds this URL as a source,
/// and OBS then presents it to Zoom / Discord / Meet as a real webcam.
///
/// Uses a raw TcpListener rather than HttpListener because HttpListener wants
/// an admin URL reservation on Windows even for localhost.
/// </summary>
public class MjpegRelayServer : IDisposable
{
    private readonly int _port;
    private readonly Func<long> _versionProvider;
    private readonly Func<byte[]?> _jpegProvider;

    private TcpListener? _listener;
    private CancellationTokenSource? _cts;

    public MjpegRelayServer(int port, Func<long> versionProvider, Func<byte[]?> jpegProvider)
    {
        _port = port;
        _versionProvider = versionProvider;
        _jpegProvider = jpegProvider;
    }

    public int Port => _port;
    public string StreamUrl => $"http://127.0.0.1:{_port}/stream";
    public string PageUrl => $"http://127.0.0.1:{_port}/";

    public void Start()
    {
        _listener = new TcpListener(IPAddress.Loopback, _port);
        _listener.Start();
        _cts = new CancellationTokenSource();
        _ = Task.Run(() => AcceptLoopAsync(_cts.Token));
    }

    private async Task AcceptLoopAsync(CancellationToken token)
    {
        while (!token.IsCancellationRequested)
        {
            TcpClient client;
            try
            {
                client = await _listener!.AcceptTcpClientAsync(token);
            }
            catch
            {
                break;
            }
            _ = Task.Run(() => HandleClientAsync(client, token), token);
        }
    }

    private async Task HandleClientAsync(TcpClient client, CancellationToken token)
    {
        try
        {
            client.NoDelay = true;
            var stream = client.GetStream();

            // Read the request line + headers.
            var reader = new StreamReader(stream, Encoding.ASCII, false, 1024, true);
            var requestLine = await reader.ReadLineAsync();
            while (true)
            {
                var line = await reader.ReadLineAsync();
                if (string.IsNullOrEmpty(line)) break;
            }

            var parts = (requestLine ?? "").Split(' ');
            var path = parts.Length > 1 ? parts[1].Split('?')[0] : "/";

            if (path == "/stream")
            {
                await SendStreamAsync(stream, token);
            }
            else
            {
                await SendIndexAsync(stream);
            }
        }
        catch
        {
            // Client went away.
        }
        finally
        {
            try { client.Close(); } catch { }
        }
    }

    private async Task SendIndexAsync(Stream stream)
    {
        // $$""" ... """ : single braces are literal (CSS), {{ }} interpolates.
        var html = $$"""
            <!DOCTYPE html><html><head><meta charset="utf-8"/>
            <title>TruePhoneCam relay</title>
            <style>body{background:#111;color:#eee;font-family:sans-serif;text-align:center;margin:0;padding:16px}
            img{max-width:96vw;display:inline-block;border:1px solid #444}</style></head>
            <body><h3>TruePhoneCam relay</h3><img src="/stream" alt="stream"/>
            <p style="color:#888;font-size:13px">Point OBS at {{StreamUrl}}</p></body></html>
            """;

        var body = Encoding.UTF8.GetBytes(html);
        var head = Encoding.ASCII.GetBytes(
            "HTTP/1.1 200 OK\r\n" +
            "Content-Type: text/html; charset=utf-8\r\n" +
            $"Content-Length: {body.Length}\r\n" +
            "Connection: close\r\n\r\n");
        await stream.WriteAsync(head);
        await stream.WriteAsync(body);
        await stream.FlushAsync();
    }

    private async Task SendStreamAsync(Stream stream, CancellationToken token)
    {
        var head = Encoding.ASCII.GetBytes(
            "HTTP/1.0 200 OK\r\n" +
            "Content-Type: multipart/x-mixed-replace; boundary=PhoneCamRelayBoundary\r\n" +
            "Cache-Control: no-cache, no-store, must-revalidate\r\n" +
            "Pragma: no-cache\r\n" +
            "Connection: close\r\n\r\n");
        await stream.WriteAsync(head);
        await stream.FlushAsync();

        long lastVersion = -1;

        while (!token.IsCancellationRequested)
        {
            var version = _versionProvider();
            if (version == lastVersion)
            {
                await Task.Delay(5, token);
                continue;
            }

            var jpeg = _jpegProvider();
            if (jpeg == null || jpeg.Length == 0)
            {
                await Task.Delay(10, token);
                continue;
            }
            lastVersion = version;

            var header = Encoding.ASCII.GetBytes(
                "--PhoneCamRelayBoundary\r\n" +
                "Content-Type: image/jpeg\r\n" +
                $"Content-Length: {jpeg.Length}\r\n\r\n");

            await stream.WriteAsync(header);
            await stream.WriteAsync(jpeg);
            await stream.WriteAsync(Encoding.ASCII.GetBytes("\r\n"));
            await stream.FlushAsync();
        }
    }

    public void Dispose()
    {
        _cts?.Cancel();
        try { _listener?.Stop(); } catch { }
        _listener = null;
        _cts?.Dispose();
        _cts = null;
    }
}
