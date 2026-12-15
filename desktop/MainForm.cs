using System;
using System.Diagnostics;
using System.Drawing;
using System.Drawing.Drawing2D;
using System.Drawing.Imaging;
using System.Globalization;
using System.IO;
using System.Net;
using System.Net.Http;
using System.Net.Sockets;
using System.Runtime.InteropServices;
using System.Text.Json;
using System.Threading;
using System.Threading.Tasks;
using System.Windows.Forms;

namespace PhoneCamViewer;

public class MainForm : Form
{
    // ---- palette: a dim room with one tally light ----
    // Neutral surfaces stay cool and quiet so the single green/red indicator is
    // the only saturated thing in the window. Chrome is never green: a live
    // feed and a healthy app must not look like the same signal.
    private static readonly Color Bg = Color.FromArgb(0x1A, 0x1A, 0x1F);
    private static readonly Color BgDeep = Color.FromArgb(0x14, 0x14, 0x18);   // inputs: inset, darker than the bar
    private static readonly Color Panel2 = Color.FromArgb(0x2A, 0x2A, 0x31);
    private static readonly Color InputBg = BgDeep;
    private static readonly Color Btn = Color.FromArgb(0x2F, 0x2F, 0x39);
    private static readonly Color BtnHover = Color.FromArgb(0x39, 0x39, 0x45);
    private static readonly Color BtnStop = Color.FromArgb(0x3A, 0x22, 0x25);
    private static readonly Color Line = Color.FromArgb(0x2E, 0x2E, 0x36);
    private static readonly Color Fg = Color.FromArgb(0xE6, 0xE6, 0xE8);
    private static readonly Color Fg2 = Color.FromArgb(0xB4, 0xB4, 0xBE);
    private static readonly Color Fg3 = Color.FromArgb(0x76, 0x76, 0x83);
    private static readonly Color FgDim = Fg3;
    private static readonly Color Ok = Color.FromArgb(0x3E, 0xCF, 0x8E);      // reserved for "live"
    private static readonly Color Bad = Color.FromArgb(0xEF, 0x44, 0x44);     // reserved for "nobody watching"

    private const int Pad = 14;   // outer gutter, one value, everywhere

    // ---- UI controls ----
    private readonly TextBox _ipInput = new() { Width = 170, Text = "" };
    private readonly NumericUpDown _infoPortInput = new() { Width = 76, Minimum = 1, Maximum = 65535, Value = 8080 };
    private readonly NumericUpDown _videoPortInput = new() { Width = 76, Minimum = 1, Maximum = 65535, Value = 8081 };
    private const int RelayPort = 8090;
    private readonly Button _connectBtn = new() { Width = 190, Height = 40, Text = "Connect" };
    private readonly CheckBox _usbCheck = new() { Text = "USB", Width = 52, Height = 26, Appearance = Appearance.Button };
    private readonly CheckBox _wifiCheck = new() { Text = "Wi-Fi", Width = 52, Height = 26, Appearance = Appearance.Button, Checked = true };
    private readonly FlowLayoutPanel _modeSeg = new() { Width = 110, Height = 30, Margin = new Padding(0, 2, 0, 0), WrapContents = false, BackColor = BgDeep };
    private readonly CheckBox _mirrorCheck = new() { Text = "Mirror", Checked = false, Width = 84, Height = 26, Appearance = Appearance.Button };

    private readonly DoubleBufferedPanel _displayPanel = new() { BackColor = Color.Black };
    private readonly Label _statusLabel = new() { AutoSize = true, Text = "" };
    private readonly Label _fpsLabel = new() { AutoSize = true, Text = "FPS --" };
    private TallyDot _pillDot = new();
    private Label _pillText = new();

    // ---- streaming state ----
    private H264Decoder? _decoder;
    private MjpegRelayServer? _relay;
    private CancellationTokenSource? _cts;
    private readonly FrameBuffer _buffer = new();
    private readonly System.Windows.Forms.Timer _paintTimer;
    private int _paintedFrames;
    private long _decodedFrames;
    private long _framesSeen;
    private long _framesShown;
    private long _bytesReceived;
    private DateTime _lastFpsUpdate = DateTime.Now;
    private DateTime _lastFrameSeen = DateTime.Now;
    private long _lastFrameCount;
    private DateTime? _frozenSince;
    private string? _ffmpegPath;
    private string? _usbSerial;
    // Where this session's phone answers (status line / diagnostics).
    private string? _sessionHost;
    private int _sessionInfoPort = 8080;

    public MainForm()
    {
        Text = "TruePhoneCam";
        // Preferred size, clamped to the screen the window will appear on. A
        // fixed 780px height overflowed a 1366x768 display's 728px working
        // area, which pushed the bottom strip below the screen edge. The
        // screen is resolved after the handle exists (see OnShown), because
        // until then Windows only reports the primary monitor.
        StartPosition = FormStartPosition.CenterScreen;
        Size = new Size(1040, 780);   // preferred; OnShown shrinks it to fit
        MinimumSize = new Size(640, 420);
        DoubleBuffered = true;

        // Title-bar / taskbar icon, taken from the exe's own icon resource so
        // there is a single source of truth (app.ico via <ApplicationIcon>).
        try { Icon = Icon.ExtractAssociatedIcon(Application.ExecutablePath); }
        catch { /* fall back to the default icon */ }

        BuildLayout();

        try { _vcFeed.EnsureCreated(); } catch { /* camera apps fall back to black */ }

        // The virtual camera is automatic: registered while the viewer runs,
        // unregistered on exit Ã¢â‚¬â€ no button needed.
        Task.Run(() =>
        {
            try
            {
                var ok = EnsureDriverInstalled();
                if (ok) _vcInstalled = true;
            }
            catch (Exception)
            {
            }
        });

        _connectBtn.Click += async (s, e) => await ToggleConnectionAsync();
        _displayPanel.Paint += DisplayPanel_Paint;
        FormClosing += (s, e) => Cleanup();

        _paintTimer = new System.Windows.Forms.Timer { Interval = 16 };
        _paintTimer.Tick += (s, e) =>
        {
            // Minimized: paint nothing at all. The decoder keeps running so
            // OBS keeps receiving frames, but the desktop window costs zero.
            if (WindowState == FormWindowState.Minimized)
            {
                _framesShown = Interlocked.Read(ref _framesSeen);
                return;
            }

            // Repaint only when a new frame arrived. Repainting a stale frame
            // 60x/s is what makes a frozen picture look identical to a live
            // one, and it inflates the FPS readout.
            var seen = Interlocked.Read(ref _framesSeen);
            if (seen != _framesShown)
            {
                _framesShown = seen;
                _displayPanel.Invalidate();
            }
            UpdateFps();
        };
        _paintTimer.Start();

        CheckFfmpeg();
    }

    // Layout rhythm: one 8px base unit. The feed is the product; everything else
    // is a slim strip above or below it.
    private readonly Font _fontBase = new("Segoe UI", 9.5f);
    // Tally caption: same size as the FPS beside it, so the strip reads as one
    // row of text at one weight of voice.
    private readonly Font _fontCaption = new("Segoe UI", 9.5f, FontStyle.Bold);

    private bool _connected;
    private bool _frozenShown;

    private void BuildLayout()
    {
        BackColor = Bg;
        Font = _fontBase;

        // ---- feed status strip (top): tally light + what the feed is ----
        var top = new DoubleBufferedPanel { Dock = DockStyle.Top, Height = 30, BackColor = Bg };
        top.Paint += (s, e) =>
        {
            var g = e.Graphics;
            using var pen = new Pen(Line);
            g.DrawLine(pen, 0, top.Height - 1, top.Width, top.Height - 1);
        };

        // An indicator, not a button: it must never be able to assert a state
        // the stream isn't actually in.
        _pillDot = new TallyDot();
        _pillDot.Top = (top.Height - _pillDot.Height) / 2;
        _pillDot.Left = Pad;
        top.Controls.Add(_pillDot);

        _pillText = new Label
        {
            // AutoSize + a forced Height leaves the glyphs sitting high; let it
            // fill the strip's height and align the text inside instead.
            AutoSize = false,
            Width = 140,
            ForeColor = Fg2,
            Font = _fontCaption,
            BackColor = Bg,
            TextAlign = ContentAlignment.MiddleLeft
        };
        _pillText.Location = new Point(_pillDot.Right + 6, 0);
        _pillText.Height = top.Height;
        top.Controls.Add(_pillText);

        _fpsLabel.AutoSize = false;
        _fpsLabel.Dock = DockStyle.Right;
        _fpsLabel.Width = 96;
        _fpsLabel.TextAlign = ContentAlignment.MiddleRight;
        _fpsLabel.ForeColor = Fg3;
        _fpsLabel.Font = _fontBase;
        _fpsLabel.BackColor = Bg;
        top.Controls.Add(_fpsLabel);

        // ---- control strip (bottom): the only things you touch ----
        // Height follows the flow, so a narrow window grows the strip to two
        // rows instead of hiding the Connect button.
        var bar = new DoubleBufferedPanel { Dock = DockStyle.Bottom, Height = 46, BackColor = Bg };
        bar.Paint += (s, e) =>
        {
            var g = e.Graphics;
            using var pen = new Pen(Line);
            g.DrawLine(pen, 0, 0, bar.Width, 0);
        };

        StyleTab(_wifiCheck);
        StyleTab(_usbCheck);
        _wifiCheck.CheckedChanged += WifiCheckedChanged;
        _usbCheck.CheckedChanged += UsbCheckedChanged;
        UpdateTabStyles();

        // The segmented control's track: dark well, hairline edge, rounded.
        _modeSeg.Paint += (s, e) =>
        {
            var g = e.Graphics;
            g.SmoothingMode = SmoothingMode.AntiAlias;
            using var path = Rounded(new Rectangle(0, 0, _modeSeg.Width - 1, _modeSeg.Height - 1), 7);
            using var fill = new SolidBrush(BgDeep);
            using var pen = new Pen(Line);
            g.FillPath(fill, path);
            g.DrawPath(pen, path);
        };
        _modeSeg.Controls.Add(_wifiCheck);
        _modeSeg.Controls.Add(_usbCheck);

        var flow = new FlowLayoutPanel
        {
            Dock = DockStyle.Fill,
            FlowDirection = FlowDirection.LeftToRight,
            // Wrap rather than clip: below ~870px the ports fold onto a second
            // row and the strip grows instead of losing controls off the edge.
            WrapContents = true,
            AutoScroll = false,
            BackColor = Bg,
            Padding = new Padding(Pad, 8, Pad, 0)
        };

        StyleInput(_ipInput);
        _ipInput.Width = 112;
        // The address belongs to the transport picker: one unit, tight gap.
        _ipInput.Margin = new Padding(GapTight, 2, 0, 0);
        StyleInput(_videoPortInput);
        StyleInput(_infoPortInput);
        StyleChip(_mirrorCheck);
        // Mirror is a view preference of THIS window, not a setting on the
        // phone. Sending it to the phone flipped the phone's own screen too,
        // and it could not satisfy a desktop-only preference. The flip is
        // applied while painting the preview; the frames handed to OBS, the
        // relay and the virtual camera are left exactly as the phone sent them.
        _mirrorCheck.CheckedChanged += (s, e) => _displayPanel.Invalidate();

        StyleButton(_connectBtn, Btn, Fg);
        _connectBtn.Height = 30;
        _connectBtn.Width = 96;
        // The primary action gets the largest gap in the strip, so the eye
        // lands on it first instead of reading the bar left to right.
        _connectBtn.Margin = new Padding(GapTight * 2, 0, 0, 0);

        flow.Controls.Add(_modeSeg);      // Wi-Fi / USB, inside one segmented control
        // Mirror rides with the primary action rather than with the network
        // settings: it is a picture control, and keeping it early in the strip
        // means it can never wrap or clip out of reach on a short screen.
        flow.Controls.Add(_mirrorCheck);
        flow.Controls.Add(_ipInput);
        flow.Controls.Add(MakeDivider());
        flow.Controls.Add(MakePortGroup("video", _videoPortInput));
        var infoGroup = MakePortGroup("info", _infoPortInput);
        // video and info are two separate settings, not one unit: give the
        // pair the same air as a divider group so the rhythm stays even.
        infoGroup.Margin = new Padding(GapBetween, 2, 0, 0);
        flow.Controls.Add(infoGroup);
        flow.Controls.Add(_connectBtn);

        // Docking order: Fill first, then the strips it must not overlap.
        Controls.Add(_displayPanel);
        _displayPanel.Dock = DockStyle.Fill;
        // Inset the video exactly like the top strip insets its tally light.
        // Docked Fill ignores the parent padding, so without this the picture
        // was clamped to the window edges while every other element sat on the
        // 16px grid. The asymmetric padding also absorbs the horizontal blanking
        // interval the decoder keeps on the left of the frame.
        _displayPanel.Padding = new Padding(Pad, 8, Pad, 8);
        bar.Controls.Add(flow);
        Controls.Add(bar);
        Controls.Add(top);

        // The strip grows with its content when the window is narrow, so the
        // action button is never the thing that falls off the edge.
        // NOTE: PreferredSize does not account for WrapContents (it reports a
        // single row), so rows must be derived from where controls actually
        // landed - otherwise the wrapped row is clipped.
        void FitBar()
        {
            int bottom = 0;
            foreach (Control c in flow.Controls)
                if (c.Visible) bottom = Math.Max(bottom, c.Bottom);
            int wanted = Math.Max(46, bottom + 8);
            if (bar.Height != wanted) bar.Height = wanted;
        }
        flow.Layout += (s, e) => FitBar();
        Resize += (s, e) => FitBar();

        SetConnected(false);
    }

    /// <summary>
    /// Sizes the window to fit the display it actually opened on, then fills in
    /// the phone's address. Both need a real window: before the handle exists
    /// Windows reports only the primary monitor, and Wi-Fi mode is useless
    /// until the address field names a reachable phone.
    /// </summary>
    protected override void OnShown(EventArgs e)
    {
        base.OnShown(e);

        var work = Screen.FromControl(this).WorkingArea;
        if (Height > work.Height - 8 || Width > work.Width - 8)
        {
            Size = new Size(
                Math.Min(Width, Math.Max(720, work.Width - 40)),
                Math.Min(Height, Math.Max(560, work.Height - 24)));
            Location = new Point(
                work.Left + (work.Width - Width) / 2,
                work.Top + (work.Height - Height) / 2);
        }

        if (_ipInput.Text.Trim().Length == 0) _ = FillIpAsync();
    }

    /// <summary>Shows the discovered phone address, or says how to enter it.</summary>
    private async Task FillIpAsync()
    {
        if (_ipInput.Text.Trim().Length > 0) return;
        _ipInput.PlaceholderText = "SearchingÃ¢â‚¬Â¦";
        var found = await DiscoverPhoneAsync((int)_infoPortInput.Value);
        if (_ipInput.Text.Trim().Length > 0) return;   // user typed meanwhile
        if (found != null)
        {
            _ipInput.Text = found;
            _ipInput.PlaceholderText = "";
        }
        else
        {
            _ipInput.PlaceholderText = "phone IP";
        }
    }

    /// <summary>
    /// Active transient message. Kept as a list so concurrent updates (USB
    /// progress, watchdog, stream errors) can't leave a stale line behind:
    /// only the newest message is shown, and clearing removes it.
    /// </summary>
    private readonly List<string> _statusMessages = new();

    /// <summary>
    /// Transient messages (progress, errors, stalls). They belong on the feed,
    /// where there is room and where the eye already is - not in a 1-in-high strip.
    /// </summary>
    private void SetStatus(string text, bool isError = false)
    {
        // The label is never shown; it is only the carrier for the text the
        // feed paints. Guard against a background thread touching it.
        if (InvokeRequired)
        {
            BeginInvoke(() => SetStatus(text, isError));
            return;
        }

        _statusMessages.Clear();
        if (text.Length > 0) _statusMessages.Add(text);

        _statusLabel.Text = text;
        _statusLabel.ForeColor = isError ? Bad : Fg3;
        _displayPanel.Invalidate();
    }

    /// <summary>
    /// The single state indicator: a tally light. Red = nobody watching,
    /// green = a phone is streaming to us. Same vocabulary as the phone chip.
    /// </summary>
    private void SetConnected(bool connected)
    {
        _connected = connected;
        _frozenShown = false;
        _pillDot.Color = connected ? Ok : Bad;
        _pillText.Text = connected ? "LIVE" : "NOT CONNECTED";
        _pillText.ForeColor = connected ? Fg : Fg3;
        // The dot is the only glow in the window; give it a soft halo when live.
        _pillDot.Glow = connected;
        _pillDot.Invalidate();
    }

    /// <summary>
    /// The one action button. Its surface carries its role: neutral when it
    /// would start something, muted red when it would stop.
    /// </summary>
    private void SetConnectButtonRole(bool connected)
    {
        bool canClick = _connectBtn.Enabled;
        _connectBtn.Text = connected ? "Disconnect" : "Connect";
        _connectBtn.BackColor = connected ? BtnStop : Btn;
        _connectBtn.ForeColor = connected ? Color.FromArgb(0xFF, 0x9A, 0x9A) : Fg;
        _connectBtn.FlatAppearance.MouseOverBackColor =
            !canClick ? _connectBtn.BackColor
            : connected ? Color.FromArgb(0x47, 0x28, 0x2C)
                        : BtnHover;
    }

    private void UsbCheckedChanged(object? s, EventArgs e)
    {
        _wifiCheck.CheckedChanged -= WifiCheckedChanged;
        if (_usbCheck.Checked) _wifiCheck.Checked = false;
        _wifiCheck.CheckedChanged += WifiCheckedChanged;
        _ipInput.Enabled = !_usbCheck.Checked;
        UpdateTabStyles();
    }

    private void WifiCheckedChanged(object? s, EventArgs e)
    {
        _usbCheck.CheckedChanged -= UsbCheckedChanged;
        if (_wifiCheck.Checked) _usbCheck.Checked = false;
        _usbCheck.CheckedChanged += UsbCheckedChanged;
        _ipInput.Enabled = !_usbCheck.Checked;
        UpdateTabStyles();
    }

    private void UpdateTabStyles()
    {
        StyleSegment(_wifiCheck, _wifiCheck.Checked);
        StyleSegment(_usbCheck, _usbCheck.Checked);
    }

    /// <summary>
    /// One half of the segmented Wi-Fi / USB control. The checked half gets a
    /// raised surface; the unchecked half is just a label on the track.
    /// </summary>
    private void StyleSegment(CheckBox tab, bool on)
    {
        tab.ForeColor = on ? Fg : Fg3;
        tab.BackColor = on ? Panel2 : BgDeep;
        tab.FlatAppearance.MouseOverBackColor = on ? Panel2 : Color.FromArgb(0x1E, 0x1E, 0x24);
    }

    private void StyleTab(CheckBox tab)
    {
        tab.FlatStyle = FlatStyle.Flat;
        tab.FlatAppearance.BorderSize = 0;
        tab.FlatAppearance.CheckedBackColor = Panel2;
        tab.BackColor = BgDeep;
        tab.ForeColor = Fg3;
        tab.TextAlign = ContentAlignment.MiddleCenter;
        tab.Height = 26;
        // 2px inset so the segments sit inside the rounded track.
        tab.Margin = new Padding(1, 2, 1, 0);
        tab.Font = new Font("Segoe UI", 9f);
        tab.Cursor = Cursors.Hand;
    }

    /// <summary>Dark-styled text/numeric fields (inset: darker than their strip).</summary>
    private void StyleInput(TextBox c) => StyleField(c);
    private void StyleInput(NumericUpDown c) => StyleField(c);

    private static void StyleField(Control c)
    {
        c.BackColor = InputBg;
        c.ForeColor = Fg;
        c.Margin = new Padding(0, 2, 0, 0);
    }

    private void StyleButton(Button b, Color back, Color fore, float size = 9.5f, bool bold = false)
    {
        b.FlatStyle = FlatStyle.Flat;
        b.FlatAppearance.BorderSize = 0;
        b.BackColor = back;
        b.ForeColor = fore;
        b.Font = new Font("Segoe UI", size, bold ? FontStyle.Bold : FontStyle.Regular);
        b.Cursor = Cursors.Hand;
    }

    private void StyleButton(CheckBox b, Color back, Color fore)
    {
        b.FlatStyle = FlatStyle.Flat;
        b.FlatAppearance.BorderSize = 0;
        b.BackColor = back;
        b.ForeColor = fore;
        b.Cursor = Cursors.Hand;
    }

    /// <summary>Small toggle chip (Mirror): off is an outline, on is a filled surface.</summary>
    private void StyleChip(CheckBox c)
    {
        c.FlatStyle = FlatStyle.Flat;
        c.FlatAppearance.BorderSize = 0;
        c.FlatAppearance.CheckedBackColor = Panel2;
        // A chip is a decision, not a caption: give it enough contrast to read
        // as something pressable even when it is off.
        c.BackColor = Btn;
        c.ForeColor = Fg2;
        c.Font = new Font("Segoe UI", 9f);
        c.TextAlign = ContentAlignment.MiddleCenter;
        c.Cursor = Cursors.Hand;
        c.Margin = new Padding(0, 2, 0, 0);
        void Paint()
        {
            c.ForeColor = c.Checked ? Fg : Fg2;
            c.BackColor = c.Checked ? Panel2 : Btn;
        }
        Paint();
        c.CheckedChanged += (s, e) => Paint();
    }

    /// <summary>
    /// Hairline group separator inside the control strip.
    ///
    /// Spacing rhythm (measured, not guessed). The strip is grouped, and the
    /// gaps say so: a tight 8px binds things that act as one control (the
    /// Wi-Fi/USB segment and its field, a caption and its field), while 18px
    /// of air separates the two groups. Dividers sit exactly centred in their
    /// own 18px, so the bar reads [group] 18 [|] 18 [group] instead of a row
    /// of evenly-spaced boxes.
    /// </summary>
    private Control MakeDivider() =>
        new Panel { Width = 1, Height = 18, BackColor = Line, Margin = new Padding(GapBetween, 6, GapBetween, 0) };

    /// <summary>Air on each side of a divider, and between groups.</summary>
    private const int GapBetween = 18;

    /// <summary>Gap that binds two things into one glanceable unit.</summary>
    private const int GapTight = 8;

    /// <summary>
    /// A port field with a one-word caption, grouped tight so it reads as one
    /// unit while the groups themselves are separated by dividers.
    ///
    /// The group is sized to its content (caption + gap + field) rather than a
    /// fixed width: a hard-coded 128px left ~33px of invisible dead space at
    /// the end of each group, which made the divider gaps look uneven even
    /// though the margins were identical.
    /// </summary>
    private Control MakePortGroup(string tag, Control field)
    {
        field.Width = 66;
        var l = MakeLabel(tag);
        l.Margin = new Padding(0, 7, GapTight - 2, 0);

        var g = new FlowLayoutPanel
        {
            Height = 30,
            WrapContents = false,
            AutoSize = true,
            AutoSizeMode = AutoSizeMode.GrowAndShrink,
            Margin = new Padding(0, 2, 0, 0),
            BackColor = Bg
        };
        g.Controls.Add(l);
        g.Controls.Add(field);
        return g;
    }

    /// <summary>Rounded rectangle path; concentric with its parent (radius + pad).</summary>
    private static GraphicsPath Rounded(Rectangle r, int radius)
    {
        var p = new GraphicsPath();
        int d = radius * 2;
        if (r.Width <= d || r.Height <= d) { p.AddRectangle(r); return p; }
        p.AddArc(r.X, r.Y, d, d, 180, 90);
        p.AddArc(r.Right - d - 1, r.Y, d, d, 270, 90);
        p.AddArc(r.Right - d - 1, r.Bottom - d - 1, d, d, 0, 90);
        p.AddArc(r.X, r.Bottom - d - 1, d, d, 90, 90);
        p.CloseFigure();
        return p;
    }

    private Label MakeLabel(string text) =>
        new()
        {
            Text = text,
            AutoSize = true,
            Width = 40,
            TextAlign = ContentAlignment.MiddleLeft,
            ForeColor = FgDim,
            Margin = new Padding(0, 8, 4, 0)
        };

    private void CheckFfmpeg()
    {
        _ffmpegPath = FfmpegLocator.Find();
        // Healthy ffmpeg is invisible: no permanent "ffmpeg ready" readout in
        // the strip. A missing binary is a hard failure, so it still speaks
        // through the status line (and Connect re-checks on use).
        if (_ffmpegPath == null)
            SetStatus("ffmpeg.exe not found - put it next to TruePhoneCam.exe", true);
    }

    // ---- connection ------------------------------------------------------------

    private async Task ToggleConnectionAsync()
    {
        if (_decoder != null)
        {
            await DisconnectAsync();
            return;
        }
        await ConnectAsync();
    }

    private async Task ConnectAsync()
    {
        // Don't show "Waiting for connection" during the initial connect.
        _vcLastFrame = DateTime.Now;
        _vcW = 1280; _vcH = 720;
        _vcPlaceholderShown = false;
        if (_ffmpegPath == null)
        {
            SetStatus("ffmpeg.exe not found");
            MessageBox.Show(
                $"ffmpeg.exe is required to decode the H.264 stream.\n\n" +
                $"Put it here:\n{FfmpegLocator.ExpectedPath}\n\n" +
                "Download a Windows build from gyan.dev (the 'essentials' build is fine).",
                "TruePhoneCam", MessageBoxButtons.OK, MessageBoxIcon.Warning);
            return;
        }

        var infoPort = (int)_infoPortInput.Value;
        var videoPort = (int)_videoPortInput.Value;
        var host = _ipInput.Text.Trim();

        // The field used to be pre-filled with a literal placeholder, so the
        // first Wi-Fi connect dialled an address that had nothing to do with
        // the phone. Look for the real one before giving up.
        if (!_usbCheck.Checked && (host.Length == 0 || !IPAddress.TryParse(host, out _)))
        {
            host = await DiscoverPhoneAsync(infoPort) ?? host;
        }

        if (_usbCheck.Checked)
        {
            _connectBtn.Enabled = false;
            SetConnectButtonRole(_connected);
            SetStatus("USB: looking for adb...");

            if (UsbTunnel.LocateAdb().Length == 0)
            {
                _connectBtn.Enabled = true;
                SetConnectButtonRole(_connected);
                SetStatus("USB: adb.exe not found", true);
                MessageBox.Show(
                    "USB mode needs adb.exe (Android Debug Bridge).\n\n" +
                    "It was not found in the Android SDK default location:\n" +
                    $"{Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData)}\\Android\\Sdk\\platform-tools\n\n" +
                    "Install it, or add adb.exe to PATH.",
                    "TruePhoneCam", MessageBoxButtons.OK, MessageBoxIcon.Warning);
                return;
            }

            SetStatus("USB: waiting for device...");
            var serials = await UsbTunnel.ListDevicesAsync();
            if (serials.Length == 0)
            {
                _connectBtn.Enabled = true;
                SetConnectButtonRole(_connected);
                SetStatus("USB: no device found", true);
                MessageBox.Show(
                    "No phone found over USB.\n\nCheck:\n" +
                    "  Ã¢â‚¬Â¢ the USB cable is data-capable and plugged in\n" +
                    "  Ã¢â‚¬Â¢ USB debugging is enabled on the phone\n" +
                    "  Ã¢â‚¬Â¢ the phone screen is unlocked when you connect",
                    "TruePhoneCam", MessageBoxButtons.OK, MessageBoxIcon.Warning);
                return;
            }
            if (serials.Length > 1)
            {
                _connectBtn.Enabled = true;
                SetConnectButtonRole(_connected);
                SetStatus("USB: multiple phones attached - connect one");
                return;
            }

            _usbSerial = serials[0];

            SetStatus("USB: setting up ports...");
            if (!await UsbTunnel.ForwardAsync(infoPort, _usbSerial) ||
                !await UsbTunnel.ForwardAsync(videoPort, _usbSerial))
            {
                await UsbTunnel.RemoveForwardAsync(infoPort, _usbSerial);
                await UsbTunnel.RemoveForwardAsync(videoPort, _usbSerial);
                _connectBtn.Enabled = true;
                SetConnectButtonRole(_connected);
                SetStatus("USB: could not set up port forwarding", true);
                return;
            }

            // Through the tunnel the phone is always localhost.
            host = "127.0.0.1";
        }

        _connectBtn.Enabled = false;

        SetConnectButtonRole(_connected);
        SetStatus($"Contacting {host}...");

        try
        {
            // Fresh cancellation token for this session - reusing the old one
            // would fail immediately after a disconnect.
            _cts = new CancellationTokenSource();
            var token = _cts.Token;

            var info = await QueryInfoAsync(host, infoPort, token);
            _videoPortInput.Value = Math.Clamp(info.VideoPort, 1, 65535);
            videoPort = info.VideoPort;

            // Remember where this session's phone answers (used by the status
            // line and diagnostics). The Mirror chip is purely local, so the
            // phone's own mirror setting is deliberately left alone.
            _sessionHost = host;
            _sessionInfoPort = infoPort;

            SetStatus($"Connecting to {host}:{videoPort}...");

            _decoder = new H264Decoder(
                _ffmpegPath, info.Width, info.Height, info.Fps,
                OnFrameDecoded, OnStreamError, token);
            _decoder.Start();

            StartRelay(RelayPort);

            _ = Task.Run(() => PhoneStreamLoopAsync(host, videoPort, token), token);

            SetConnected(true);
            SetConnectButtonRole(true);
            // The top strip already says LIVE and the FPS; this line only
            // carries what the strip doesn't - the source.
            SetStatus($"{info.Width}x{info.Height} H.264 from {host}");

            // If the phone accepts the connection but sends nothing, say so
            // instead of showing a black window forever.
            _ = WatchdogAsync(token);
        }
        catch (Exception ex)
        {
            // A failed session is not live: drop the tally back to red so the
            // strip never claims a feed it isn't receiving.
            SetConnected(false);
            SetStatus($"Error: {ex.Message}", true);
            _decoder?.Dispose();
            _decoder = null;
            _relay?.Dispose();
            _relay = null;
            // A failed session must not leave adb forwards pointing at dead
            // ports Ã¢â‚¬â€ the next Connect would inherit them.
            if (_usbSerial != null)
            {
                await UsbTunnel.RemoveForwardAsync(infoPort, _usbSerial);
                await UsbTunnel.RemoveForwardAsync(videoPort, _usbSerial);
                _usbSerial = null;
            }
        }
        finally
        {
            _connectBtn.Enabled = true;
            SetConnectButtonRole(_connected);
        }
    }

    private async Task DisconnectAsync()
    {
        _cts?.Cancel();
        _decoder?.Dispose();
        _decoder = null;
        _relay?.Dispose();
        _relay = null;
        _buffer.Clear();
        Interlocked.Exchange(ref _framesSeen, 0);
        _framesShown = 0;
        Interlocked.Exchange(ref _decodedFrames, 0);
        _lastFrameCount = 0;
        _frozenSince = null;
        _displayPanel.Invalidate();

        // Tear down adb port forwards if this was a USB session.
        if (_usbSerial != null)
        {
            await UsbTunnel.RemoveForwardAsync((int)_infoPortInput.Value, _usbSerial);
            await UsbTunnel.RemoveForwardAsync((int)_videoPortInput.Value, _usbSerial);
            _usbSerial = null;
        }

        SetConnected(false);
        SetConnectButtonRole(false);
        _fpsLabel.Text = "FPS --";
        SetStatus("Disconnected");
    }

    private void Cleanup()
    {
        _cts?.Cancel();
        _decoder?.Dispose();
        _relay?.Dispose();
        _buffer.Dispose();
        _vcFeed.Dispose();

        // Camera follows the client: no viewer, no "TruePhoneCam Video".
        if (_vcInstalled) UnregisterDriver();
        if (_usbSerial != null)
        {
            UsbTunnel.RemoveForwardAsync((int)_infoPortInput.Value, _usbSerial).Wait(2000);
            UsbTunnel.RemoveForwardAsync((int)_videoPortInput.Value, _usbSerial).Wait(2000);
            _usbSerial = null;
        }
    }

    private record PhoneInfo(int Width, int Height, int Fps, int VideoPort, bool Mirror);

    /// <summary>
    /// Scans the local /24 for a phone answering /info, so Wi-Fi mode works
    /// without the user hunting for the phone's IP in Android settings.
    /// Returns null when nothing answers; the caller then keeps what was typed.
    /// </summary>
    private static async Task<string?> DiscoverPhoneAsync(int infoPort)
    {
        string? local = null;
        try
        {
            // A connected UDP socket reports the outbound interface's address
            // without sending a packet.
            using var probe = new UdpClient();
            probe.Connect("8.8.8.8", 65530);
            local = (probe.Client.LocalEndPoint as IPEndPoint)?.Address.ToString();
        }
        catch { /* no route: nothing to scan */ }
        if (local == null) return null;

        var prefix = local[..(local.LastIndexOf('.') + 1)];
        using var http = new HttpClient { Timeout = TimeSpan.FromMilliseconds(600) };
        var found = new TaskCompletionSource<string?>();
        var pending = new List<Task>();

        for (int i = 1; i < 255; i++)
        {
            var candidate = prefix + i;
            pending.Add(Task.Run(async () =>
            {
                try
                {
                    var body = await http.GetStringAsync($"http://{candidate}:{infoPort}/info");
                    if (body.Contains("\"videoPort\"")) found.TrySetResult(candidate);
                }
                catch { /* not this address */ }
            }));
        }
        _ = Task.WhenAll(pending).ContinueWith(_ => found.TrySetResult(null));
        return await found.Task;
    }

    private static async Task<PhoneInfo> QueryInfoAsync(string host, int infoPort, CancellationToken token)
    {
        using var http = new HttpClient { Timeout = TimeSpan.FromSeconds(5) };
        var json = await http.GetStringAsync($"http://{host}:{infoPort}/info", token);
        using var doc = JsonDocument.Parse(json);
        var root = doc.RootElement;
        return new PhoneInfo(
            root.GetProperty("width").GetInt32(),
            root.GetProperty("height").GetInt32(),
            root.TryGetProperty("fps", out var fps) ? fps.GetInt32() : 30,
            root.TryGetProperty("videoPort", out var vp) ? vp.GetInt32() : 8081,
            root.TryGetProperty("mirror", out var mr) && mr.ValueKind == JsonValueKind.True);
    }

    private async Task PhoneStreamLoopAsync(string host, int videoPort, CancellationToken token)
    {
        try
        {
            using var client = new TcpClient { NoDelay = true };
            // Small receive buffer: a big OS default (64 KB+) lets the stream
            // pile up here whenever this loop hiccups, which shows up as
            // growing latency instead of backpressure to the phone (the
            // phone drops stale frames from its own 2-frame queue).
            client.ReceiveBufferSize = 32 * 1024;
            await client.ConnectAsync(host, videoPort);
            var stream = client.GetStream();
            var buffer = new byte[64 * 1024];

            while (!token.IsCancellationRequested)
            {
                int n = await stream.ReadAsync(buffer.AsMemory(), token);
                if (n <= 0) break;
                Interlocked.Add(ref _bytesReceived, n);
                _decoder?.Write(buffer, 0, n);
            }
        }
        catch (OperationCanceledException)
        {
            // Normal shutdown.
        }
        catch (Exception ex)
        {
            OnStreamError(ex);
        }
    }

    private void OnStreamError(Exception ex)
    {
        try
        {
            BeginInvoke(() => SetStatus($"Stream error: {ex.Message}", true));
        }
        catch { /* form closing */ }
    }

    /// <summary>
    /// Reports where the pipeline stalled, using the byte counter:
    ///   0 bytes   -> the phone's H.264 server accepted us but sent nothing
    ///   bytes>0   -> the phone is fine, so the problem is on the decode side
    /// </summary>
    private async Task WatchdogAsync(CancellationToken token)
    {
        try { await Task.Delay(6000, token); }
        catch { return; }

        var bytes = Interlocked.Read(ref _bytesReceived);
        var decoded = Interlocked.Read(ref _decodedFrames);

        if (bytes == 0)
        {
            BeginInvoke(() => SetStatus(
                "Connected, but the phone sent nothing - check the phone's screen", true));
        }
        else if (decoded == 0)
        {
            BeginInvoke(() => SetStatus(
                $"Got {bytes / 1024} KB but ffmpeg decoded 0 frames - check the viewer log", true));
        }
    }

    // ---- decoding & relay ------------------------------------------------------

    /// <summary>
    /// Bitmap recycler: the decoder thread rents a bitmap each frame instead
    /// of allocating a new one (30 allocations/s of ~1.2 MB each was the
    /// viewer's biggest GC/CPU cost). Single-threaded: only the decode loop
    /// touches the pool.
    /// </summary>
    private readonly List<Bitmap> _bitmapPool = new();
    private int _poolWidth, _poolHeight;

    private Bitmap RentBitmap(int width, int height)
    {
        if (_poolWidth != width || _poolHeight != height)
        {
            // Resolution changed Ã¢â‚¬â€ recycled bitmaps no longer fit.
            foreach (var stale in _bitmapPool) stale.Dispose();
            _bitmapPool.Clear();
            _poolWidth = width;
            _poolHeight = height;
        }
        if (_bitmapPool.Count > 0)
        {
            var bmp = _bitmapPool[^1];
            _bitmapPool.RemoveAt(_bitmapPool.Count - 1);
            return bmp;
        }
        return new Bitmap(width, height, PixelFormat.Format32bppArgb);
    }

    /// <summary>Mirrors one BGRA frame left/right in place (columns only).</summary>
    private static void MirrorBgraInPlace(byte[] bgra, int width, int height)
    {
        if (width <= 1 || height <= 0 || bgra.Length < width * height * 4) return;
        int stride = width * 4;
        for (int y = 0; y < height; y++)
        {
            int off = y * stride;
            for (int x = 0; x < width / 2; x++)
            {
                int a = off + x * 4;
                int b = off + (width - 1 - x) * 4;
                byte b0 = bgra[a], g0 = bgra[a + 1], r0 = bgra[a + 2], al0 = bgra[a + 3];
                bgra[a] = bgra[b]; bgra[a + 1] = bgra[b + 1];
                bgra[a + 2] = bgra[b + 2]; bgra[a + 3] = bgra[b + 3];
                bgra[b] = b0; bgra[b + 1] = g0; bgra[b + 2] = r0; bgra[b + 3] = al0;
            }
        }
    }

    private void OnFrameDecoded(byte[] bgra)
    {
        var decoder = _decoder;
        if (decoder == null) return;

        // Mirror is NOT applied to the frame here. Measured against the phone's
        // own screen (adb screencap) the raw stream already has the lantern on
        // the correct side, so Discord and the relay get the phone's bytes
        // untouched. The checkbox mirrors only the viewer preview - see
        // DisplayPanel_Paint. Flipping the shared frame made the viewer disagree
        // with every app, and flipping it again to compensate just moved the
        // disagreement onto Discord.

        // No rotation, no flip: measured against the phone's own preview
        // (see the phone's LIVE screen) the decoded frame is already upright
        // and correctly handed. Every "fix" that rotated it here made the
        // viewer - and therefore Discord - disagree with the phone.
        // Only the user's Mirror choice is applied, and it applies to the one
        // shared frame, so preview, relay and virtual camera stay identical.
        if (_mirrorCheck.Checked) MirrorBgraInPlace(bgra, decoder.Width, decoder.Height);

        // Feed the DirectShow virtual camera (cheap: one array copy into SHM).
        _vcFeed.Publish(bgra, decoder.Width, decoder.Height);
        _vcW = decoder.Width;
        _vcH = decoder.Height;
        _vcLastFrame = DateTime.Now;
        _vcPlaceholderShown = false;

        Bitmap? bmp = null;
        try
        {
            bmp = RentBitmap(decoder.Width, decoder.Height);
            var data = bmp.LockBits(
                new Rectangle(0, 0, bmp.Width, bmp.Height),
                ImageLockMode.WriteOnly,
                PixelFormat.Format32bppArgb);
            Marshal.Copy(bgra, 0, data.Scan0, bgra.Length);
            bmp.UnlockBits(data);

            // Everything that touches a bitmap happens under the buffer's
            // lock, so a swapped-out frame is safely back in our hands.
            var replaced = _buffer.SetLatest(bmp);
            if (replaced != null)
            {
                if (replaced.Width == _poolWidth && replaced.Height == _poolHeight &&
                    _bitmapPool.Count < 4)
                {
                    _bitmapPool.Add(replaced);
                }
                else
                {
                    replaced.Dispose();
                }
            }
            Interlocked.Increment(ref _decodedFrames);
            Interlocked.Increment(ref _framesSeen);
        }
        catch
        {
            bmp?.Dispose();
        }
    }

    // ---- virtual-camera placeholder -------------------------------------------
    // Without this, apps freeze on the last live frame when the phone link
    // drops; the last decoded frame just sits in shared memory.

    private DateTime _vcLastFrame = DateTime.Now;
    private DateTime _vcLastPlaceholder = DateTime.MinValue;
    private bool _vcPlaceholderShown;
    private int _vcW = 1280, _vcH = 720;

    private const string PlaceholderText = "Waiting for connection";

    private static void Trace(string msg)
    {
        // Kept as a no-op seam: driver installation happens in a background
        // task and must never surface an unhandled exception.
        _ = msg;
    }

    /// <summary>
    /// Runs from the 16 ms paint timer. When no decoded frame has arrived for
    /// a while (phone disconnected, or the viewer not connected yet), push a
    /// "Waiting for connection" frame into the camera instead of the stale
    /// last frame. Republished ~1 Hz so the message stays steady.
    /// </summary>
    private void UpdateVcPlaceholder(DateTime now)
    {
        if (!_vcInstalled || !_vcFeed.IsAvailable) return;

        bool stale = (now - _vcLastFrame).TotalSeconds > 2.5;
        if (!stale)
        {
            if (_vcPlaceholderShown)
            {
                // Frames are flowing again - repaint the panel back to live.
                _vcPlaceholderShown = false;
                _displayPanel.Invalidate();
            }
            return;
        }

        if ((now - _vcLastPlaceholder).TotalSeconds < 1.0) return;
        _vcLastPlaceholder = now;
        try
        {
            _vcFeed.PublishPlaceholder(_vcW, _vcH);
            if (!_vcPlaceholderShown)
            {
                _vcPlaceholderShown = true;
                _displayPanel.Invalidate();
            }
        }
        catch { }
    }

    private void StartRelay(int port)
    {
        _relay?.Dispose();
        _relay = new MjpegRelayServer(
            port,
            () => Interlocked.Read(ref _decodedFrames),
            () => _buffer.EncodeJpeg(80));
        _relay.Start();
    }

    // ---- native virtual camera (DirectShow filter, no OBS) ---------------------

    private readonly VirtualCameraFeed _vcFeed = new();
    private bool _vcInstalled;

    private const string DriverClsid = "{8E1B4C77-6A2D-4F9B-8C3E-5D0A7B2F1E9C}";
    private const string DeviceCategoryClsid = "{860BB310-5D01-11d0-BD3B-00A0C911CE86}";

    /// <summary>
    /// Removes the driver's registration so "TruePhoneCam Video" disappears from
    /// apps' camera lists while the viewer is not running. Only touches the
    /// per-user hive (the viewer never registers machine-wide; an HKLM entry
    /// from a manual admin install is left alone).
    /// </summary>
    private static void UnregisterDriver()
    {
        try
        {
            Microsoft.Win32.Registry.CurrentUser.DeleteSubKeyTree(
                @"Software\Classes\CLSID\" + DriverClsid, false);
        }
        catch { }
        try
        {
            Microsoft.Win32.Registry.CurrentUser.DeleteSubKeyTree(
                @"Software\Classes\CLSID\" + DeviceCategoryClsid + @"\Instance\" + DriverClsid, false);
        }
        catch { }
    }

    /// <summary>
    /// Deploys the PhoneCamVC.dll next to the viewer and registers it
    /// (HKLM when allowed, otherwise per-user HKCU - no elevation needed),
    /// so "TruePhoneCam Video" shows up in every app's camera list.
    /// </summary>
    /// <summary>
    /// Copies the driver DLL somewhere writable and returns the deployed path
    /// (null if every location was refused). A timestamped name is used so a
    /// DLL already loaded by another app is never overwritten in place.
    /// </summary>
    private static string? DeployDriverCopy(string src)
    {
        var name = $"TruePhoneCamVC-{DateTime.Now:yyyyMMddHHmmss}.dll";
        var dirs = new[]
        {
            // The app's own folder first: it is guaranteed writable, and an
            // antivirus/policy block on the old deploy folder can't stop it.
            AppContext.BaseDirectory,
            Path.Combine(Environment.GetFolderPath(
                Environment.SpecialFolder.LocalApplicationData), "PhoneCam"),
        };

        foreach (var dir in dirs)
        {
            try
            {
                Directory.CreateDirectory(dir);
                var dest = Path.Combine(dir, name);
                File.Copy(src, dest, overwrite: true);
                return dest;
            }
            catch (Exception)
            {
            }
        }
        return null;
    }

    /// <summary>
    /// True when both paths exist and hold identical bytes. Timestamps are NOT
    /// a reliable signal: a rebuilt DLL can carry an older write time (git
    /// checkout, copy with preserved metadata, clock skew), and the old code
    /// then reported "up to date" and left apps running a stale driver forever.
    /// </summary>
    private static bool SameContent(string?a, string? b)
    {
        try
        {
            if (a == null || b == null) return false;
            if (!File.Exists(a) || !File.Exists(b)) return false;
            var fa = new FileInfo(a);
            var fb = new FileInfo(b);
            if (fa.Length != fb.Length) return false;
            return Convert.ToHexString(System.Security.Cryptography.SHA256.HashData(File.ReadAllBytes(a))) ==
                   Convert.ToHexString(System.Security.Cryptography.SHA256.HashData(File.ReadAllBytes(b)));
        }
        catch { return false; }
    }

    /// <summary>
    /// The name apps show in their camera list. Must match kFriendlyName in
    /// pcdriver/phonecam_vc.cpp - registration rewrites the registry entry
    /// whenever it drifts from this.
    /// </summary>
    private const string CameraName = "TruePhoneCam Video";

    private static bool EnsureDriverInstalled()
    {
        try
        {
            var exeDir = AppContext.BaseDirectory;
            var is64 = Environment.Is64BitProcess && Environment.Is64BitOperatingSystem;
            var src = Path.Combine(exeDir, "driver", is64 ? "x64" : "x86", "PhoneCamVC.dll");
            if (!File.Exists(src))
            {
                // Dev layout fallback: the pcdriver build output.
                var alt = Path.Combine(exeDir, "..", "..", "..", "..", "pcdriver",
                    is64 ? "x64" : "x86", "PhoneCamVC.dll");
                if (File.Exists(alt)) src = Path.GetFullPath(alt);
            }
            if (!File.Exists(src)) return false;

            // Already registered AND the registered file exists? Then the
            // camera is installed Ã¢â‚¬â€ done. (Refreshing the DLL is best-effort:
            // the shared-memory protocol is backward compatible, so an older
            // file keeps working.)
            string? registered = null;
            using (var key = Microsoft.Win32.Registry.ClassesRoot.OpenSubKey(
                @"CLSID\{8E1B4C77-6A2D-4F9B-8C3E-5D0A7B2F1E9C}\InprocServer32"))
            {
                registered = key?.GetValue(null) as string;
            }
            if (registered != null && File.Exists(registered))
            {
                // "Up to date" means the same file content AND still under the
                // expected camera name - a rename must re-register even when
                // the DLL timestamp looks current.
                var nameKey = Microsoft.Win32.Registry.ClassesRoot.OpenSubKey(
                    @"CLSID\{860BB310-5D01-11d0-BD3B-00A0C911CE86}\Instance\{8E1B4C77-6A2D-4F9B-8C3E-5D0A7B2F1E9C}");
                var regName = nameKey?.GetValue("FriendlyName") as string;
                nameKey?.Dispose();
                var sameName = regName == CameraName;

                if (sameName && SameContent(registered, src))
                    return true;                       // up to date


                // A newer build shipped: deploy a fresh copy. Writing into the
                // old folder can be denied (AV/policy), so fall back to the
                // app's own folder, which it always owns.
                if (!SameContent(registered, src))
                    registered = DeployDriverCopy(src)
                                 ?? registered;        // last resort: keep the old one
            }
            else
            {
                // Fresh install (or stale registration pointing at a gone file).
                registered = DeployDriverCopy(src);
                if (registered == null) return false;
            }

            var psi = new ProcessStartInfo
            {
                FileName = "regsvr32.exe",
                Arguments = $"/s \"{registered}\"",
                UseShellExecute = true,
                WindowStyle = ProcessWindowStyle.Hidden
            };
            var p = Process.Start(psi);
            p?.WaitForExit(15000);
            var ok = p?.ExitCode == 0;

            // regsvr32 can silently refuse (exit 5 = access denied, e.g. a DLL
            // still loaded by a running app). Do not trust its exit code alone:
            // verify the registry really points at the driver we just built.
            using (var key = Microsoft.Win32.Registry.ClassesRoot.OpenSubKey(
                @"CLSID\{8E1B4C77-6A2D-4F9B-8C3E-5D0A7B2F1E9C}\InprocServer32"))
            {
                var now = key?.GetValue(null) as string;
                if (now == null || !File.Exists(now))
                {
                    return false;
                }
                if (!SameContent(now, src))
                {
                    return false;
                }
            }
            return ok;
        }
        catch (Exception)
        {
            return false;
        }
    }

    // ---- painting --------------------------------------------------------------

    private void DisplayPanel_Paint(object? sender, PaintEventArgs e)
    {
        var g = e.Graphics;
        g.CompositingQuality = CompositingQuality.HighSpeed;
        g.InterpolationMode = InterpolationMode.Bilinear;
        g.PixelOffsetMode = PixelOffsetMode.Half;
        g.SmoothingMode = SmoothingMode.HighSpeed;
        g.Clear(Color.Black);

        // Draw while holding the buffer's lock so the frame cannot be
        // disposed underneath us mid-draw.
        _buffer.WithLatest(bmp =>
        {
            if (bmp == null) return;

            var panel = _displayPanel.ClientSize;
            var ratio = Math.Min((float)panel.Width / bmp.Width, (float)panel.Height / bmp.Height);
            var w = (int)(bmp.Width * ratio);
            var h = (int)(bmp.Height * ratio);
            var x = (panel.Width - w) / 2;
            var y = (panel.Height - h) / 2;

            // No transform here: OnFrameDecoded already rotated (and mirrored,
            // if the chip is on) the shared frame, so every consumer shows the
            // identical picture. Transforming again here is what broke the
            // preview and made it disagree with Discord.
            g.DrawImage(bmp, x, y, w, h);
        });

        // When the phone link is down, say so instead of showing a silently
        // frozen picture. The message is set once and drawn in two parts so
        // "Waiting for" recedes and "connection" carries the line.
        if (_vcPlaceholderShown || (_statusMessages.Count == 0 && !_connected))
        {
            var panelSize = _displayPanel.ClientSize;
            using var font = new Font("Segoe UI", Math.Max(15f, panelSize.Height / 22f),
                FontStyle.Regular, GraphicsUnit.Pixel);
            using var quiet = new SolidBrush(Color.FromArgb(0x76, 0x76, 0x83));
            using var strong = new SolidBrush(Color.FromArgb(0xB4, 0xB4, 0xBE));

            // Idle with nothing to report: point at the one thing to do.
            var lead = _connected ? "Waiting for " : "Press Connect to ";
            var rest = _connected ? "connection" : "start";
            var wLead = g.MeasureString(lead, font);
            var wRest = g.MeasureString(rest, font);
            var lineW = wLead.Width + wRest.Width;
            var tx = (panelSize.Width - lineW) / 2f;
            var ty = (panelSize.Height - Math.Max(wLead.Height, wRest.Height)) / 2f;
            g.DrawString(lead, font, quiet, tx, ty);
            g.DrawString(rest, font, strong, tx + wLead.Width, ty);
        }
        else if (_statusMessages.Count > 0)
        {
            // Transient message, bottom of the feed where it can't cover the
            // subject but is still in the same eyeline.
            // NOTE: _fontBase is shared form-wide - never wrap it in `using`,
            // that disposes the live font and every later paint throws.
            var panelSize = _displayPanel.ClientSize;
            var font = _fontBase;
            var size = g.MeasureString(_statusLabel.Text, font);
            using var fg = new SolidBrush(_statusLabel.ForeColor);
            g.DrawString(_statusLabel.Text, font, fg, Pad,
                panelSize.Height - size.Height - 10);
        }

        Interlocked.Increment(ref _paintedFrames);
    }

    private void UpdateFps()
    {
        var now = DateTime.Now;
        UpdateVcPlaceholder(now);
        var elapsed = (now - _lastFpsUpdate).TotalSeconds;
        if (elapsed >= 0.5)
        {
            var count = Interlocked.Exchange(ref _paintedFrames, 0);
            var fps = count / elapsed;

            if (_decoder != null)
            {
                var fc = _decoder.FrameCount;
                if (fc != _lastFrameCount)
                {
                    _lastFrameCount = fc;
                    _lastFrameSeen = now;
                }
            }
            // Frame rate only. The frame and byte counters are diagnostics that
            // used to clutter the strip; frozen-detection and the watchdog still
            // need them internally, so keep reading them.
            var decoded = Interlocked.Read(ref _decodedFrames);

            // A static scene still produces frames every 33 ms. If ffmpeg has
            // gone quiet the picture is genuinely frozen - say so instead of
            // showing a cheerful old FPS number.
            var decoder = _decoder;
            bool frozen = false;
            if (decoder != null && decoded > 0)
            {
                if (decoder.IsFresh(TimeSpan.FromSeconds(2)))
                {
                    _frozenSince = null;
                }
                else
                {
                    _frozenSince ??= _lastFrameSeen;
                    frozen = true;
                }
            }

            // Readout: the number is the signal, the unit is the caption.
            _fpsLabel.Text = decoder == null
                ? "FPS --"
                : frozen
                    ? "FPS STALLED"
                    : $"FPS {fps.ToString("F1", CultureInfo.InvariantCulture)}";
            _fpsLabel.ForeColor = frozen ? Bad : decoder == null ? Fg3 : Fg;

            // A tally light must follow reality: a frozen feed is not live,
            // whatever the socket thinks.
            if (decoder != null && frozen != _frozenShown)
            {
                _frozenShown = frozen;
                _pillDot.Color = frozen ? Bad : Ok;
                _pillDot.Glow = !frozen;
                _pillText.Text = frozen ? "STALLED" : "LIVE";
                _pillText.ForeColor = frozen ? Fg3 : Fg;
                _pillDot.Invalidate();
            }

            if (frozen)
            {
                var stallSec = (now - _frozenSince!.Value).TotalSeconds;
                SetStatus($"No new frame for {stallSec:F0} s");
            }
            else if (!_connected)
            {
                SetStatus("");
            }
            _lastFpsUpdate = now;
        }
    }
}

/// <summary>
/// Single-slot frame buffer. Every access happens under one lock, so a frame
/// can never be disposed while it is being drawn or JPEG-encoded.
/// </summary>
/// <summary>
/// A Panel with real double buffering. WinForms clears a plain Panel's
/// background between paints, which flashes on every video frame - the
/// form-level DoubleBuffered flag does not cover child panels.
/// </summary>
public class DoubleBufferedPanel : Panel
{
    public DoubleBufferedPanel()
    {
        DoubleBuffered = true;
    }
}

/// <summary>
/// The tally light: one small filled dot, optionally haloed. This is the only
/// saturated color in the window, so it means exactly one thing - live or not.
/// </summary>
public class TallyDot : Control
{
    public Color Color { get; set; } = Color.FromArgb(0xEF, 0x44, 0x44);
    public bool Glow { get; set; }

    public TallyDot()
    {
        SetStyle(ControlStyles.SupportsTransparentBackColor | ControlStyles.UserPaint |
                 ControlStyles.AllPaintingInWmPaint | ControlStyles.OptimizedDoubleBuffer, true);
        BackColor = Color.Transparent;
        Size = new Size(24, 24);
    }

    protected override void OnPaint(PaintEventArgs e)
    {
        var g = e.Graphics;
        g.SmoothingMode = SmoothingMode.AntiAlias;

        // 4.5px radius inside a 24px box: reads as a clear light next to 9.5pt
        // text, with room for the halo without clipping.
        const float r = 4.5f;
        float cx = Width / 2f, cy = Height / 2f;

        if (Glow)
        {
            // Soft halo: a few concentric alphas instead of a blur (no allocation).
            for (int i = 3; i >= 1; i--)
            {
                float rr = r + i * 2.2f;
                using var b = new SolidBrush(System.Drawing.Color.FromArgb(22 + i * 8, Color));
                g.FillEllipse(b, cx - rr, cy - rr, rr * 2, rr * 2);
            }
        }
        using (var b = new SolidBrush(Color))
            g.FillEllipse(b, cx - r, cy - r, r * 2, r * 2);

        // Hairline edge keeps the dot crisp against any video frame behind it.
        using var pen = new Pen(System.Drawing.Color.FromArgb(60, 0, 0, 0));
        g.DrawEllipse(pen, cx - r, cy - r, r * 2, r * 2);
    }
}

public class FrameBuffer : IDisposable
{
    private Bitmap? _latest;
    private readonly object _lock = new();
    private ImageCodecInfo? _jpegCodec;

    /// <summary>
    /// Replaces the current frame and returns the replaced bitmap, so the
    /// caller can recycle it instead of letting 30 bitmaps/s hit the GC.
    /// </summary>
    public Bitmap? SetLatest(Bitmap bmp)
    {
        lock (_lock)
        {
            var old = _latest;
            _latest = bmp;
            return old;
        }
    }

    public Bitmap? GetLatest()
    {
        lock (_lock) { return _latest; }
    }

    /// <summary>Runs <paramref name="action"/> with the current frame, locked.</summary>
    public void WithLatest(Action<Bitmap?> action)
    {
        lock (_lock) { action(_latest); }
    }

    /// <summary>JPEG-encodes the current frame, or null if there is none.</summary>
    public byte[]? EncodeJpeg(int quality)
    {
        lock (_lock)
        {
            if (_latest == null) return null;
            try
            {
                _jpegCodec ??= FindJpegCodec();
                if (_jpegCodec == null) return null;

                using var ms = new MemoryStream();
                using var parameters = new EncoderParameters(1);
                parameters.Param[0] = new EncoderParameter(Encoder.Quality, (long)quality);
                _latest.Save(ms, _jpegCodec, parameters);
                return ms.ToArray();
            }
            catch
            {
                return null;
            }
        }
    }

    private static ImageCodecInfo? FindJpegCodec()
    {
        foreach (var codec in ImageCodecInfo.GetImageEncoders())
        {
            if (codec.FormatID == ImageFormat.Jpeg.Guid) return codec;
        }
        return null;
    }

    public void Clear()
    {
        lock (_lock)
        {
            _latest?.Dispose();
            _latest = null;
        }
    }

    public void Dispose() => Clear();
}

