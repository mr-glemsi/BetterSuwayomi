using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.Drawing;
using System.Drawing.Drawing2D;
using System.Globalization;
using System.IO;
using System.Linq;
using System.Net;
using System.Net.NetworkInformation;
using System.Runtime.InteropServices;
using System.Text;
using System.Text.RegularExpressions;
using System.Threading;
using System.Threading.Tasks;
using System.Windows.Forms;

class Launcher : Form {
    enum ServerState { Stopped, Starting, Running, Stopping }
    enum ButtonVariant { Primary, Secondary, Danger }

    [DllImport("user32.dll")]
    static extern bool SetProcessDPIAware();

    [DllImport("dwmapi.dll")]
    static extern int DwmSetWindowAttribute(IntPtr hwnd, int attr, ref int attrValue, int attrSize);

    // Palette: Original Suwayomi dark charcoal + BetterSuwayomi Ember Orange
    static readonly Color BgTabBar = Color.FromArgb(35, 37, 42);         // #23252A
    static readonly Color BgSurface = Color.FromArgb(43, 46, 53);        // #2B2E35
    static readonly Color BgInput = Color.FromArgb(32, 35, 41);          // #202329
    static readonly Color BgHover = Color.FromArgb(52, 56, 66);          // #343842
    static readonly Color BorderSubtle = Color.FromArgb(61, 66, 78);     // #3D424E
    static readonly Color Accent = Color.FromArgb(255, 122, 26);         // #FF7A1A
    static readonly Color AccentHover = Color.FromArgb(255, 143, 61);    // #FF8F3D
    static readonly Color AccentPressed = Color.FromArgb(224, 101, 11);  // #E0650B
    static readonly Color AccentSoft = Color.FromArgb(56, 40, 29);       // #38281D
    static readonly Color AccentSoftBorder = Color.FromArgb(124, 68, 30);// #7C441E
    static readonly Color TextPrimary = Color.FromArgb(240, 242, 245);   // #F0F2F5
    static readonly Color TextMuted = Color.FromArgb(167, 176, 190);     // #A7B0BE
    static readonly Color TextDim = Color.FromArgb(119, 128, 142);       // #77808E
    static readonly Color DangerBg = Color.FromArgb(68, 37, 43);         // #44252B
    static readonly Color DangerHover = Color.FromArgb(86, 45, 53);      // #562D35
    static readonly Color DangerBorder = Color.FromArgb(130, 57, 70);    // #823946
    static readonly Color DangerText = Color.FromArgb(255, 154, 166);    // #FF9AA6
    static readonly Color SuccessText = Color.FromArgb(110, 231, 183);   // #6EE7B7

    static GraphicsPath CreateRoundRectPath(Rectangle rect, int radius) {
        var path = new GraphicsPath();
        if (rect.Width <= 0 || rect.Height <= 0) {
            return path;
        }
        int d = Math.Min(radius * 2, Math.Min(rect.Width, rect.Height));
        if (d <= 0) {
            path.AddRectangle(rect);
            return path;
        }
        path.AddArc(rect.X, rect.Y, d, d, 180, 90);
        path.AddArc(rect.Right - d, rect.Y, d, d, 270, 90);
        path.AddArc(rect.Right - d, rect.Bottom - d, d, d, 0, 90);
        path.AddArc(rect.X, rect.Bottom - d, d, d, 90, 90);
        path.CloseFigure();
        return path;
    }

    sealed class TopTabButton : Control {
        bool hovered;
        bool selected;

        public TopTabButton() {
            SetStyle(ControlStyles.UserPaint | ControlStyles.AllPaintingInWmPaint | ControlStyles.OptimizedDoubleBuffer | ControlStyles.ResizeRedraw | ControlStyles.StandardClick, true);
            TabStop = true;
            Cursor = Cursors.Hand;
            BackColor = BgTabBar;
            Margin = Padding.Empty;
        }

        public bool Selected {
            get { return selected; }
            set {
                if (selected != value) {
                    selected = value;
                    Invalidate();
                }
            }
        }

        protected override bool ShowFocusCues { get { return false; } }

        protected override void OnMouseEnter(EventArgs e) {
            hovered = true;
            Invalidate();
            base.OnMouseEnter(e);
        }

        protected override void OnMouseLeave(EventArgs e) {
            hovered = false;
            Invalidate();
            base.OnMouseLeave(e);
        }

        protected override void OnKeyDown(KeyEventArgs e) {
            if (e.KeyCode == Keys.Space || e.KeyCode == Keys.Enter) {
                e.Handled = true;
                OnClick(EventArgs.Empty);
            }
            base.OnKeyDown(e);
        }

        protected override void OnGotFocus(EventArgs e) { Invalidate(); base.OnGotFocus(e); }
        protected override void OnLostFocus(EventArgs e) { Invalidate(); base.OnLostFocus(e); }

        protected override void OnPaint(PaintEventArgs e) {
            Color bg = selected ? Color.FromArgb(48, 42, 38) : (hovered ? Color.FromArgb(46, 49, 57) : BgTabBar);
            using (var bgBrush = new SolidBrush(bg)) {
                e.Graphics.FillRectangle(bgBrush, ClientRectangle);
            }

            if (selected) {
                int barH = 3;
                Rectangle bar = new Rectangle(6, Height - barH, Math.Max(12, Width - 12), barH);
                using (var accentBrush = new SolidBrush(Accent)) {
                    e.Graphics.FillRectangle(accentBrush, bar);
                }
            } else if (Focused) {
                using (var focusPen = new Pen(BorderSubtle, 1f)) {
                    e.Graphics.DrawRectangle(focusPen, 1, 1, Width - 3, Height - 3);
                }
            }

            Font drawFont = selected ? new Font(Font, FontStyle.Bold) : Font;
            Color textCol = selected ? Color.White : (hovered ? TextPrimary : Color.FromArgb(180, 188, 200));
            try {
                TextRenderer.DrawText(
                    e.Graphics,
                    Text,
                    drawFont,
                    ClientRectangle,
                    textCol,
                    TextFormatFlags.HorizontalCenter | TextFormatFlags.VerticalCenter | TextFormatFlags.EndEllipsis | TextFormatFlags.NoPrefix
                );
            } finally {
                if (selected) {
                    drawFont.Dispose();
                }
            }
        }
    }

    sealed class StatusLine : Control {
        Color dotColor = TextDim;

        public StatusLine() {
            SetStyle(ControlStyles.UserPaint | ControlStyles.AllPaintingInWmPaint | ControlStyles.OptimizedDoubleBuffer | ControlStyles.ResizeRedraw, true);
            TabStop = false;
            BackColor = BgTabBar;
        }

        public void SetStatus(string text, Color dot) {
            Text = text ?? "";
            dotColor = dot;
            Invalidate();
        }

        protected override void OnPaint(PaintEventArgs e) {
            using (var bg = new SolidBrush(BgTabBar)) {
                e.Graphics.FillRectangle(bg, ClientRectangle);
            }
            e.Graphics.SmoothingMode = SmoothingMode.AntiAlias;
            int dotSize = 8;
            int dotY = (Height - dotSize) / 2;
            int textW = TextRenderer.MeasureText(Text, Font).Width;
            int totalW = Math.Min(Width - 16, dotSize + 7 + textW);
            int startX = Math.Max(8, (Width - totalW) / 2);

            using (var brush = new SolidBrush(dotColor)) {
                e.Graphics.FillEllipse(brush, startX, dotY, dotSize, dotSize);
            }
            Rectangle textRect = new Rectangle(startX + dotSize + 7, 0, Math.Max(0, Width - (startX + dotSize + 15)), Height);
            TextRenderer.DrawText(
                e.Graphics,
                Text,
                Font,
                textRect,
                TextMuted,
                TextFormatFlags.VerticalCenter | TextFormatFlags.Left | TextFormatFlags.EndEllipsis | TextFormatFlags.NoPrefix
            );
        }
    }

    sealed class RoundedButton : Control {
        bool hovered;
        bool pressed;
        ButtonVariant variant = ButtonVariant.Secondary;

        public RoundedButton() {
            SetStyle(ControlStyles.UserPaint | ControlStyles.AllPaintingInWmPaint | ControlStyles.OptimizedDoubleBuffer | ControlStyles.ResizeRedraw | ControlStyles.StandardClick, true);
            TabStop = true;
            Cursor = Cursors.Hand;
            BackColor = BgSurface;
        }

        public ButtonVariant Variant {
            get { return variant; }
            set { variant = value; Invalidate(); }
        }

        protected override bool ShowFocusCues { get { return false; } }

        protected override void OnMouseEnter(EventArgs e) {
            hovered = true;
            Invalidate();
            base.OnMouseEnter(e);
        }

        protected override void OnMouseLeave(EventArgs e) {
            hovered = false;
            pressed = false;
            Invalidate();
            base.OnMouseLeave(e);
        }

        protected override void OnMouseDown(MouseEventArgs e) {
            if (e.Button == MouseButtons.Left && Enabled) {
                pressed = true;
                Focus();
                Invalidate();
            }
            base.OnMouseDown(e);
        }

        protected override void OnMouseUp(MouseEventArgs e) {
            pressed = false;
            Invalidate();
            base.OnMouseUp(e);
        }

        protected override void OnKeyDown(KeyEventArgs e) {
            if (Enabled && (e.KeyCode == Keys.Space || e.KeyCode == Keys.Enter)) {
                e.Handled = true;
                OnClick(EventArgs.Empty);
            }
            base.OnKeyDown(e);
        }

        protected override void OnGotFocus(EventArgs e) { Invalidate(); base.OnGotFocus(e); }
        protected override void OnLostFocus(EventArgs e) { Invalidate(); base.OnLostFocus(e); }

        protected override void OnEnabledChanged(EventArgs e) {
            Cursor = Enabled ? Cursors.Hand : Cursors.Default;
            if (!Enabled) {
                hovered = false;
                pressed = false;
            }
            Invalidate();
            base.OnEnabledChanged(e);
        }

        protected override void OnPaintBackground(PaintEventArgs e) {
            Color outer = Parent != null ? Parent.BackColor : BgSurface;
            using (var outerBrush = new SolidBrush(outer)) {
                e.Graphics.FillRectangle(outerBrush, ClientRectangle);
            }
        }

        protected override void OnPaint(PaintEventArgs e) {
            e.Graphics.SmoothingMode = SmoothingMode.AntiAlias;
            Rectangle rect = new Rectangle(0, 0, Width - 1, Height - 1);

            Color fill;
            Color border;
            Color fg;

            if (!Enabled) {
                fill = Color.FromArgb(37, 40, 47);
                border = BorderSubtle;
                fg = TextDim;
            } else if (variant == ButtonVariant.Primary) {
                fill = pressed ? AccentPressed : (hovered ? AccentHover : Accent);
                border = fill;
                fg = Color.FromArgb(20, 22, 26);
            } else if (variant == ButtonVariant.Danger) {
                fill = pressed ? Color.FromArgb(56, 28, 33) : (hovered ? DangerHover : DangerBg);
                border = hovered ? DangerText : DangerBorder;
                fg = DangerText;
            } else {
                fill = pressed ? Color.FromArgb(40, 44, 52) : (hovered ? BgHover : Color.FromArgb(55, 59, 69));
                border = Focused ? Accent : (hovered ? Color.FromArgb(85, 92, 108) : BorderSubtle);
                fg = TextPrimary;
            }

            using (var path = CreateRoundRectPath(rect, 5))
            using (var brush = new SolidBrush(fill))
            using (var pen = new Pen(border, Focused && Enabled ? 1.4f : 1f)) {
                e.Graphics.FillPath(brush, path);
                e.Graphics.DrawPath(pen, path);
            }

            TextRenderer.DrawText(
                e.Graphics,
                Text,
                Font,
                ClientRectangle,
                fg,
                TextFormatFlags.HorizontalCenter | TextFormatFlags.VerticalCenter | TextFormatFlags.EndEllipsis | TextFormatFlags.NoPrefix
            );
        }
    }

    sealed class RoundedTextBox : Panel {
        public readonly TextBox Inner = new TextBox();
        bool focused;

        public RoundedTextBox() {
            SetStyle(ControlStyles.UserPaint | ControlStyles.AllPaintingInWmPaint | ControlStyles.OptimizedDoubleBuffer | ControlStyles.ResizeRedraw, true);
            BackColor = BgSurface;
            Padding = new Padding(9, 6, 9, 5);
            Height = 30;

            Inner.BorderStyle = BorderStyle.None;
            Inner.Dock = DockStyle.Fill;
            Inner.BackColor = BgInput;
            Inner.ForeColor = TextPrimary;

            Inner.GotFocus += (o, e) => { focused = true; Invalidate(); };
            Inner.LostFocus += (o, e) => { focused = false; Invalidate(); };
            Click += (o, e) => Inner.Focus();
            Controls.Add(Inner);
        }

        public string InnerText {
            get { return Inner.Text; }
            set { Inner.Text = value ?? ""; }
        }

        public bool ReadOnly {
            get { return Inner.ReadOnly; }
            set {
                Inner.ReadOnly = value;
                Color bg = value ? Color.FromArgb(36, 39, 46) : BgInput;
                Inner.BackColor = bg;
                Inner.ForeColor = value ? TextMuted : TextPrimary;
                Invalidate();
            }
        }

        protected override void OnEnabledChanged(EventArgs e) {
            Inner.Enabled = Enabled;
            Inner.BackColor = Enabled ? (Inner.ReadOnly ? Color.FromArgb(36, 39, 46) : BgInput) : Color.FromArgb(36, 39, 46);
            Inner.ForeColor = Enabled ? (Inner.ReadOnly ? TextMuted : TextPrimary) : TextDim;
            Invalidate();
            base.OnEnabledChanged(e);
        }

        protected override void OnPaintBackground(PaintEventArgs e) {
            Color outer = Parent != null ? Parent.BackColor : BgSurface;
            using (var outerBrush = new SolidBrush(outer)) {
                e.Graphics.FillRectangle(outerBrush, ClientRectangle);
            }
            e.Graphics.SmoothingMode = SmoothingMode.AntiAlias;
            Rectangle rect = new Rectangle(0, 0, Width - 1, Height - 1);
            Color fill = Enabled ? (Inner.ReadOnly ? Color.FromArgb(36, 39, 46) : BgInput) : Color.FromArgb(36, 39, 46);
            Color border = focused && Enabled ? Accent : BorderSubtle;
            using (var path = CreateRoundRectPath(rect, 5))
            using (var brush = new SolidBrush(fill))
            using (var pen = new Pen(border, focused ? 1.4f : 1f)) {
                e.Graphics.FillPath(brush, path);
                e.Graphics.DrawPath(pen, path);
            }
        }

        protected override void OnPaint(PaintEventArgs e) {
        }
    }

    sealed class DarkCheckBox : Control {
        bool checkedState;
        bool hovered;

        public event EventHandler CheckedChanged;

        public DarkCheckBox() {
            SetStyle(ControlStyles.UserPaint | ControlStyles.AllPaintingInWmPaint | ControlStyles.OptimizedDoubleBuffer | ControlStyles.ResizeRedraw | ControlStyles.StandardClick, true);
            TabStop = true;
            Cursor = Cursors.Hand;
            BackColor = BgSurface;
            Height = 26;
        }

        public bool Checked {
            get { return checkedState; }
            set {
                if (checkedState != value) {
                    checkedState = value;
                    Invalidate();
                    if (CheckedChanged != null) {
                        CheckedChanged(this, EventArgs.Empty);
                    }
                }
            }
        }

        protected override bool ShowFocusCues { get { return false; } }

        protected override void OnMouseEnter(EventArgs e) {
            hovered = true;
            Invalidate();
            base.OnMouseEnter(e);
        }

        protected override void OnMouseLeave(EventArgs e) {
            hovered = false;
            Invalidate();
            base.OnMouseLeave(e);
        }

        protected override void OnClick(EventArgs e) {
            if (Enabled) {
                Focus();
                Checked = !Checked;
            }
            base.OnClick(e);
        }

        protected override void OnKeyDown(KeyEventArgs e) {
            if (Enabled && (e.KeyCode == Keys.Space || e.KeyCode == Keys.Enter)) {
                e.Handled = true;
                Checked = !Checked;
            }
            base.OnKeyDown(e);
        }

        protected override void OnEnabledChanged(EventArgs e) {
            Cursor = Enabled ? Cursors.Hand : Cursors.Default;
            Invalidate();
            base.OnEnabledChanged(e);
        }

        protected override void OnGotFocus(EventArgs e) { Invalidate(); base.OnGotFocus(e); }
        protected override void OnLostFocus(EventArgs e) { Invalidate(); base.OnLostFocus(e); }

        protected override void OnPaint(PaintEventArgs e) {
            using (var bg = new SolidBrush(Parent != null ? Parent.BackColor : BgSurface)) {
                e.Graphics.FillRectangle(bg, ClientRectangle);
            }
            e.Graphics.SmoothingMode = SmoothingMode.AntiAlias;
            int boxSize = 17;
            int boxY = (Height - boxSize) / 2;
            Rectangle boxRect = new Rectangle(0, boxY, boxSize, boxSize);

            Color fill = !Enabled
                ? Color.FromArgb(37, 40, 47)
                : (checkedState ? (hovered ? AccentHover : Accent) : (hovered ? BgHover : BgInput));
            Color border = !Enabled
                ? BorderSubtle
                : (checkedState ? fill : (Focused ? Accent : (hovered ? Color.FromArgb(95, 104, 122) : Color.FromArgb(74, 82, 98))));

            using (var path = CreateRoundRectPath(boxRect, 4))
            using (var brush = new SolidBrush(fill))
            using (var pen = new Pen(border, 1.2f)) {
                e.Graphics.FillPath(brush, path);
                e.Graphics.DrawPath(pen, path);
            }

            if (checkedState) {
                Color tickColor = Enabled ? Color.FromArgb(20, 22, 26) : TextDim;
                using (var tickPen = new Pen(tickColor, 2f)) {
                    tickPen.StartCap = LineCap.Round;
                    tickPen.EndCap = LineCap.Round;
                    tickPen.LineJoin = LineJoin.Round;
                    e.Graphics.DrawLines(tickPen, new PointF[] {
                        new PointF(boxRect.X + 3.8f, boxRect.Y + 8.6f),
                        new PointF(boxRect.X + 7.2f, boxRect.Y + 12.1f),
                        new PointF(boxRect.X + 13.2f, boxRect.Y + 5.2f),
                    });
                }
            }

            Rectangle textRect = new Rectangle(boxSize + 9, 0, Math.Max(0, Width - boxSize - 9), Height);
            TextRenderer.DrawText(
                e.Graphics,
                Text,
                Font,
                textRect,
                Enabled ? TextPrimary : TextDim,
                TextFormatFlags.VerticalCenter | TextFormatFlags.Left | TextFormatFlags.EndEllipsis | TextFormatFlags.NoPrefix
            );
        }
    }

    sealed class DarkNumericBox : Control {
        readonly TextBox edit = new TextBox();
        readonly RoundedButton minusBtn = new RoundedButton();
        readonly RoundedButton plusBtn = new RoundedButton();
        decimal min = 0;
        decimal max = 100;
        decimal val = 0;
        bool focused;

        public Func<decimal, decimal, decimal> StepNormalizer;

        public DarkNumericBox() {
            SetStyle(ControlStyles.UserPaint | ControlStyles.AllPaintingInWmPaint | ControlStyles.OptimizedDoubleBuffer | ControlStyles.ResizeRedraw, true);
            BackColor = BgSurface;
            Size = new Size(124, 30);

            minusBtn.Text = "−";
            minusBtn.Width = 27;
            minusBtn.Dock = DockStyle.Left;
            minusBtn.TabStop = false;
            minusBtn.Click += (o, e) => StepBy(-1);

            plusBtn.Text = "+";
            plusBtn.Width = 27;
            plusBtn.Dock = DockStyle.Right;
            plusBtn.TabStop = false;
            plusBtn.Click += (o, e) => StepBy(1);

            var editWrap = new Panel {
                Dock = DockStyle.Fill,
                Padding = new Padding(4, 6, 4, 4),
                BackColor = BgInput,
            };
            edit.BorderStyle = BorderStyle.None;
            edit.Dock = DockStyle.Fill;
            edit.TextAlign = HorizontalAlignment.Center;
            edit.BackColor = BgInput;
            edit.ForeColor = TextPrimary;

            edit.GotFocus += (o, e) => { focused = true; Invalidate(); };
            edit.LostFocus += (o, e) => {
                focused = false;
                CommitPendingInput();
                Invalidate();
            };
            edit.KeyDown += (o, e) => {
                if (e.KeyCode == Keys.Up) {
                    e.Handled = true;
                    StepBy(1);
                } else if (e.KeyCode == Keys.Down) {
                    e.Handled = true;
                    StepBy(-1);
                } else if (e.KeyCode == Keys.Enter) {
                    e.SuppressKeyPress = true;
                    CommitPendingInput();
                }
            };

            editWrap.Controls.Add(edit);
            Controls.Add(editWrap);
            Controls.Add(plusBtn);
            Controls.Add(minusBtn);
            SyncText();
        }

        public decimal Minimum {
            get { return min; }
            set { min = value; if (val < min) Value = min; }
        }

        public decimal Maximum {
            get { return max; }
            set { max = value; if (val > max) Value = max; }
        }

        public decimal Value {
            get { return val; }
            set {
                decimal clamped = Math.Max(min, Math.Min(max, Math.Round(value, 0)));
                if (StepNormalizer != null) {
                    clamped = StepNormalizer(val, clamped);
                }
                val = Math.Max(min, Math.Min(max, clamped));
                SyncText();
            }
        }

        void SyncText() {
            edit.Text = val.ToString(CultureInfo.InvariantCulture);
        }

        void StepBy(decimal delta) {
            if (!Enabled) {
                return;
            }
            CommitPendingInput();
            Value = val + delta;
        }

        public void CommitPendingInput() {
            decimal parsed;
            if (decimal.TryParse(edit.Text.Trim(), NumberStyles.Integer, CultureInfo.InvariantCulture, out parsed)) {
                Value = parsed;
            } else {
                SyncText();
            }
        }

        protected override void OnEnabledChanged(EventArgs e) {
            minusBtn.Enabled = Enabled;
            plusBtn.Enabled = Enabled;
            edit.Enabled = Enabled;
            Color bg = Enabled ? BgInput : Color.FromArgb(36, 39, 46);
            edit.BackColor = bg;
            if (edit.Parent != null) {
                edit.Parent.BackColor = bg;
            }
            edit.ForeColor = Enabled ? TextPrimary : TextDim;
            Invalidate();
            base.OnEnabledChanged(e);
        }

        protected override void OnPaint(PaintEventArgs e) {
            base.OnPaint(e);
            Rectangle rect = new Rectangle(0, 0, Width - 1, Height - 1);
            using (var pen = new Pen(focused && Enabled ? Accent : BorderSubtle, 1f)) {
                e.Graphics.DrawRectangle(pen, rect);
            }
        }
    }

    sealed class DarkTrayColorTable : ProfessionalColorTable {
        public override Color MenuItemSelected { get { return AccentSoft; } }
        public override Color MenuItemBorder { get { return AccentSoftBorder; } }
        public override Color MenuBorder { get { return BorderSubtle; } }
        public override Color ToolStripDropDownBackground { get { return BgTabBar; } }
        public override Color ImageMarginGradientBegin { get { return BgTabBar; } }
        public override Color ImageMarginGradientMiddle { get { return BgTabBar; } }
        public override Color ImageMarginGradientEnd { get { return BgTabBar; } }
        public override Color SeparatorDark { get { return BorderSubtle; } }
        public override Color SeparatorLight { get { return BorderSubtle; } }
    }

    sealed class DarkTrayRenderer : ToolStripProfessionalRenderer {
        public DarkTrayRenderer() : base(new DarkTrayColorTable()) {
            RoundedEdges = false;
        }

        protected override void OnRenderItemText(ToolStripItemTextRenderEventArgs e) {
            e.TextColor = e.Item.Selected ? AccentHover : TextPrimary;
            base.OnRenderItemText(e);
        }
    }

    readonly string data = Path.Combine(
        Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
        "BetterSuwayomi",
        "Desktop"
    );
    const string url = "http://127.0.0.1:24567/library";
    const string cloudflareUrl = "http://127.0.0.1:24567/cloudflare";

    readonly NotifyIcon tray = new NotifyIcon();
    readonly RoundedButton primaryBtn = new RoundedButton();
    readonly RoundedButton stopBtn = new RoundedButton();
    readonly RoundedButton restartBtn = new RoundedButton();
    readonly StatusLine statusLine = new StatusLine();
    readonly Panel restartNoticeHost = new Panel();
    readonly DarkCheckBox browser = new DarkCheckBox();
    readonly DarkCheckBox cef = new DarkCheckBox();
    readonly RoundedTextBox stores = new RoundedTextBox();
    readonly ListBox repos = new ListBox();
    readonly List<Control> settingControls = new List<Control>();
    readonly List<DarkNumericBox> numericBoxes = new List<DarkNumericBox>();
    readonly List<Action> readSettingsActions = new List<Action>();
    readonly List<Func<string, string>> applySettingsActions = new List<Func<string, string>>();

    RoundedButton addRepoBtn;
    RoundedButton removeRepoBtn;
    Process server;
    ServerState state = ServerState.Stopped;
    Color currentDotColor = TextDim;
    bool appExiting;
    bool isCheckMode;

    string ConfigPath { get { return Path.Combine(data, "server.conf"); } }
    string StopFile { get { return Path.Combine(data, "desktop.stop"); } }

    protected override void OnHandleCreated(EventArgs e) {
        base.OnHandleCreated(e);
        ApplyDwmDarkChrome();
    }

    void ApplyDwmDarkChrome() {
        try {
            int useDark = 1;
            if (DwmSetWindowAttribute(Handle, 20, ref useDark, sizeof(int)) != 0) {
                DwmSetWindowAttribute(Handle, 19, ref useDark, sizeof(int));
            }
            int captionBgr = 0x0025201E; // #1E2025
            int textBgr = 0x00EFECEA;    // #EAECEF
            int borderBgr = 0x001A7AFF;  // #FF7A1A
            DwmSetWindowAttribute(Handle, 35, ref captionBgr, sizeof(int));
            DwmSetWindowAttribute(Handle, 36, ref textBgr, sizeof(int));
            DwmSetWindowAttribute(Handle, 34, ref borderBgr, sizeof(int));
        } catch {
        }
    }

    static string DetectNewLine(string content) {
        return content.Contains("\r\n") ? "\r\n" : "\n";
    }

    static bool TryReadRawValue(string cfg, string key, out string rawValue) {
        var pattern = @"(?m)^[ \t]*server\." + Regex.Escape(key) + @"[ \t]*=[ \t]*([^#\r\n]*)";
        var match = Regex.Match(cfg, pattern);
        if (match.Success) {
            rawValue = match.Groups[1].Value.Trim();
            return true;
        }
        rawValue = "";
        return false;
    }

    static bool ReadBoolSetting(string cfg, string key, bool defaultValue) {
        string raw;
        if (!TryReadRawValue(cfg, key, out raw)) {
            return defaultValue;
        }
        if (string.Equals(raw, "true", StringComparison.OrdinalIgnoreCase)) {
            return true;
        }
        if (string.Equals(raw, "false", StringComparison.OrdinalIgnoreCase)) {
            return false;
        }
        return defaultValue;
    }

    static decimal ReadDecimalSetting(string cfg, string key, decimal defaultValue, decimal min, decimal max) {
        string raw;
        if (!TryReadRawValue(cfg, key, out raw)) {
            return defaultValue;
        }
        decimal parsed;
        if (!decimal.TryParse(raw, NumberStyles.Float, CultureInfo.InvariantCulture, out parsed)) {
            return defaultValue;
        }
        if (parsed < min) {
            return min;
        }
        if (parsed > max) {
            return max;
        }
        return parsed;
    }

    static string UpsertSetting(string cfg, string key, string value) {
        string pattern = @"(?m)^([ \t]*server\." + Regex.Escape(key) + @"[ \t]*=[ \t]*)([^#\r\n]*?)([ \t]*(?:#[^\r\n]*)?)(?=\r?$)";
        if (Regex.IsMatch(cfg, pattern)) {
            return Regex.Replace(cfg, pattern, m => m.Groups[1].Value + value + m.Groups[3].Value, RegexOptions.Multiline);
        }
        string nl = DetectNewLine(cfg);
        if (cfg.Length > 0 && !cfg.EndsWith("\n") && !cfg.EndsWith("\r")) {
            cfg += nl;
        }
        return cfg + "server." + key + " = " + value + nl;
    }

    static string UpsertExtensionStores(string cfg, string[] storeUrls) {
        string joined = "[" + string.Join(", ", storeUrls.Select(u => "\"" + u + "\"")) + "]";
        string pattern = @"(?ms)^[ \t]*server\.extensionStores[ \t]*=[ \t]*\[.*?\]";
        if (Regex.IsMatch(cfg, pattern)) {
            return Regex.Replace(cfg, pattern, "server.extensionStores = " + joined);
        }
        string nl = DetectNewLine(cfg);
        if (cfg.Length > 0 && !cfg.EndsWith("\n") && !cfg.EndsWith("\r")) {
            cfg += nl;
        }
        return cfg + "server.extensionStores = " + joined + nl;
    }

    static string ResolveJavaExecutable() {
        var candidates = new List<string>();
        candidates.Add(Path.Combine(Application.StartupPath, "jre", "bin", "javaw.exe"));
        candidates.Add(@"C:\Program Files\Zulu\zulu-25\bin\javaw.exe");

        string javaHome = Environment.GetEnvironmentVariable("JAVA_HOME");
        if (!string.IsNullOrWhiteSpace(javaHome)) {
            candidates.Add(Path.Combine(javaHome.Trim(), "bin", "javaw.exe"));
        }

        string pathEnv = Environment.GetEnvironmentVariable("PATH") ?? "";
        foreach (string dir in pathEnv.Split(';')) {
            string trimmed = dir.Trim();
            if (trimmed.Length > 0) {
                candidates.Add(Path.Combine(trimmed, "javaw.exe"));
            }
        }

        foreach (string candidate in candidates) {
            if (File.Exists(candidate)) {
                return candidate;
            }
        }
        return null;
    }

    static void CopyDirectoryRecursive(string sourceDir, string destDir) {
        Directory.CreateDirectory(destDir);
        foreach (string file in Directory.GetFiles(sourceDir)) {
            File.Copy(file, Path.Combine(destDir, Path.GetFileName(file)), true);
        }
        foreach (string subDir in Directory.GetDirectories(sourceDir)) {
            CopyDirectoryRecursive(subDir, Path.Combine(destDir, Path.GetFileName(subDir)));
        }
    }

    void SyncBundledWebUI() {
        string bundled = Path.Combine(Application.StartupPath, "webUI");
        if (!Directory.Exists(bundled)) {
            return;
        }
        string target = Path.Combine(data, "webUI");
        string bundledRevPath = Path.Combine(bundled, "revision");
        string targetRevPath = Path.Combine(target, "revision");
        string bundledRev = File.Exists(bundledRevPath) ? File.ReadAllText(bundledRevPath).Trim() : "";
        string targetRev = File.Exists(targetRevPath) ? File.ReadAllText(targetRevPath).Trim() : "";

        bool needsSync = !Directory.Exists(target)
            || !File.Exists(Path.Combine(target, "index.html"))
            || (bundledRev.Length > 0 && bundledRev != targetRev);
        if (!needsSync) {
            return;
        }

        string staging = target + ".new";
        string backup = target + ".old";
        if (Directory.Exists(staging)) {
            Directory.Delete(staging, true);
        }
        CopyDirectoryRecursive(bundled, staging);
        if (Directory.Exists(backup)) {
            try { Directory.Delete(backup, true); } catch { }
        }
        if (Directory.Exists(target)) {
            Directory.Move(target, backup);
        }
        Directory.Move(staging, target);
        if (Directory.Exists(backup)) {
            try { Directory.Delete(backup, true); } catch { }
        }
    }

    void OpenTarget(string target, bool isDirectory) {
        try {
            if (isDirectory) {
                Directory.CreateDirectory(target);
            }
            Process.Start(new ProcessStartInfo(target) { UseShellExecute = true });
        } catch (Exception ex) {
            SetStatus("Açılamadı: " + ex.Message);
        }
    }

    void ShowMain() {
        Show();
        WindowState = FormWindowState.Normal;
        Activate();
    }

    void OpenBrowser() {
        if (state == ServerState.Running) {
            OpenTarget(url, false);
        } else {
            ShowMain();
        }
    }

    void SetStatus(string text) {
        statusLine.SetStatus(text ?? "", currentDotColor);
    }

    void RefreshRepoScrollWidth() {
        int maxWidth = 0;
        foreach (object item in repos.Items) {
            int w = TextRenderer.MeasureText(item.ToString(), repos.Font).Width;
            if (w > maxWidth) {
                maxWidth = w;
            }
        }
        repos.HorizontalExtent = Math.Max(maxWidth + 24, repos.ClientSize.Width);
    }

    void ApplyState(ServerState nextState, string statusText = null) {
        state = nextState;
        bool isStopped = nextState == ServerState.Stopped;

        switch (nextState) {
            case ServerState.Stopped:
                currentDotColor = TextDim;
                primaryBtn.Text = "Başlat";
                primaryBtn.Width = 116;
                primaryBtn.Enabled = true;
                stopBtn.Visible = false;
                stopBtn.Enabled = false;
                restartBtn.Visible = false;
                restartBtn.Enabled = false;
                break;
            case ServerState.Starting:
                currentDotColor = AccentHover;
                primaryBtn.Text = "Başlatılıyor…";
                primaryBtn.Width = 128;
                primaryBtn.Enabled = false;
                stopBtn.Visible = true;
                stopBtn.Enabled = true;
                restartBtn.Visible = false;
                restartBtn.Enabled = false;
                break;
            case ServerState.Running:
                currentDotColor = SuccessText;
                primaryBtn.Text = "Tarayıcıda Aç";
                primaryBtn.Width = 126;
                primaryBtn.Enabled = true;
                stopBtn.Visible = true;
                stopBtn.Enabled = true;
                restartBtn.Visible = true;
                restartBtn.Enabled = true;
                break;
            case ServerState.Stopping:
                currentDotColor = DangerText;
                primaryBtn.Enabled = false;
                stopBtn.Visible = true;
                stopBtn.Enabled = false;
                restartBtn.Visible = true;
                restartBtn.Enabled = false;
                break;
        }

        foreach (Control ctrl in settingControls) {
            ctrl.Enabled = isStopped;
        }
        if (addRepoBtn != null) {
            addRepoBtn.Enabled = isStopped && stores.InnerText.Trim().Length > 0;
        }
        if (removeRepoBtn != null) {
            removeRepoBtn.Enabled = isStopped && repos.SelectedIndex >= 0;
        }
        restartNoticeHost.Visible = !isStopped;

        if (statusText != null) {
            SetStatus(statusText);
        } else {
            statusLine.SetStatus(statusLine.Text, currentDotColor);
        }
    }

    static Panel CreateSpacer(int height, Color bg) {
        return new Panel {
            Dock = DockStyle.Top,
            Height = height,
            BackColor = bg,
        };
    }

    static void StackTop(Panel container, params Control[] topToBottom) {
        for (int i = topToBottom.Length - 1; i >= 0; i--) {
            topToBottom[i].Dock = DockStyle.Top;
            container.Controls.Add(topToBottom[i]);
        }
    }

    Launcher(bool check) {
        SuspendLayout();
        isCheckMode = check;
        AutoScaleDimensions = new SizeF(96F, 96F);
        AutoScaleMode = AutoScaleMode.Dpi;
        Text = "BetterSuwayomi Launcher";
        Font = new Font("Segoe UI", 9.5f);
        Icon = Icon.ExtractAssociatedIcon(Application.ExecutablePath);
        BackColor = BgSurface;
        ForeColor = TextPrimary;
        ClientSize = new Size(476, 540);
        FormBorderStyle = FormBorderStyle.FixedSingle;
        MaximizeBox = false;
        StartPosition = FormStartPosition.CenterScreen;

        Directory.CreateDirectory(data);
        string initialCfg = File.Exists(ConfigPath) ? File.ReadAllText(ConfigPath) : "";

        // 1. Top 3x4 Borderless Tab Bar (matches original Suwayomi-Server Launcher structure)
        var tabBar = new Panel {
            Dock = DockStyle.Top,
            Height = 100,
            BackColor = BgTabBar,
        };
        var tabGrid = new TableLayoutPanel {
            Dock = DockStyle.Fill,
            BackColor = BgTabBar,
            ColumnCount = 4,
            RowCount = 3,
            Padding = new Padding(4, 2, 4, 0),
            Margin = Padding.Empty,
        };
        for (int c = 0; c < 4; c++) {
            tabGrid.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 25f));
        }
        for (int r = 0; r < 3; r++) {
            tabGrid.RowStyles.Add(new RowStyle(SizeType.Percent, 33.3333f));
        }
        var tabBorder = new Panel { Dock = DockStyle.Bottom, Height = 1, BackColor = BorderSubtle };
        tabBar.Controls.Add(tabGrid);
        tabBar.Controls.Add(tabBorder);

        // 2. Bottom Centered Footer
        var footer = new Panel {
            Dock = DockStyle.Bottom,
            Height = 76,
            BackColor = BgTabBar,
            Padding = new Padding(12, 4, 12, 8),
        };
        var footerBorder = new Panel { Dock = DockStyle.Top, Height = 1, BackColor = BorderSubtle };

        statusLine.Dock = DockStyle.Top;
        statusLine.Height = 22;
        statusLine.Font = new Font(Font.FontFamily, 8.25f, FontStyle.Regular);

        var footerBtnCenter = new TableLayoutPanel {
            Dock = DockStyle.Fill,
            ColumnCount = 3,
            RowCount = 1,
            BackColor = BgTabBar,
            Margin = Padding.Empty,
            Padding = Padding.Empty,
        };
        footerBtnCenter.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 50f));
        footerBtnCenter.ColumnStyles.Add(new ColumnStyle(SizeType.AutoSize));
        footerBtnCenter.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 50f));
        footerBtnCenter.RowStyles.Add(new RowStyle(SizeType.Percent, 100f));

        var footerFlow = new FlowLayoutPanel {
            AutoSize = true,
            FlowDirection = FlowDirection.LeftToRight,
            WrapContents = false,
            BackColor = BgTabBar,
            Margin = new Padding(0, 4, 0, 0),
            Padding = Padding.Empty,
        };

        primaryBtn.Variant = ButtonVariant.Primary;
        primaryBtn.Font = new Font(Font, FontStyle.Bold);
        primaryBtn.Size = new Size(116, 34);
        primaryBtn.Margin = new Padding(4, 0, 4, 0);
        primaryBtn.Click += (o, e) => {
            if (state == ServerState.Running) {
                OpenBrowser();
                Hide();
            } else if (state == ServerState.Stopped) {
                StartServer(isCheckMode);
            }
        };

        restartBtn.Variant = ButtonVariant.Secondary;
        restartBtn.Text = "Yeniden Başlat";
        restartBtn.Size = new Size(122, 34);
        restartBtn.Margin = new Padding(4, 0, 4, 0);
        restartBtn.Click += (o, e) => RestartServer();

        stopBtn.Variant = ButtonVariant.Danger;
        stopBtn.Text = "Durdur";
        stopBtn.Size = new Size(82, 34);
        stopBtn.Margin = new Padding(4, 0, 4, 0);
        stopBtn.Click += (o, e) => StopServer(false);

        footerFlow.Controls.Add(primaryBtn);
        footerFlow.Controls.Add(restartBtn);
        footerFlow.Controls.Add(stopBtn);
        footerBtnCenter.Controls.Add(footerFlow, 1, 0);

        footer.Controls.Add(footerBtnCenter);
        footer.Controls.Add(statusLine);
        footer.Controls.Add(footerBorder);

        // 3. Open Middle Content Surface (clean FlatLaf aesthetic)
        var contentHost = new Panel {
            Dock = DockStyle.Fill,
            BackColor = BgSurface,
            Padding = new Padding(28, 22, 28, 16),
        };

        restartNoticeHost.Dock = DockStyle.Top;
        restartNoticeHost.Height = 38;
        restartNoticeHost.BackColor = BgSurface;
        restartNoticeHost.Padding = new Padding(0, 0, 0, 10);
        restartNoticeHost.Visible = false;

        var restartBanner = new Panel {
            Dock = DockStyle.Fill,
            BackColor = AccentSoft,
            Padding = new Padding(10, 0, 10, 0),
        };
        restartBanner.Paint += (o, e) => {
            using (var pen = new Pen(AccentSoftBorder, 1f)) {
                e.Graphics.DrawRectangle(pen, 0, 0, restartBanner.Width - 1, restartBanner.Height - 1);
            }
        };
        var restartNoticeLbl = new Label {
            Text = "Ayarlar sunucu durdurulduğunda değiştirilebilir.",
            ForeColor = AccentHover,
            BackColor = AccentSoft,
            Dock = DockStyle.Fill,
            Font = new Font(Font.FontFamily, 8.25f, FontStyle.Regular),
            TextAlign = ContentAlignment.MiddleLeft,
        };
        restartBanner.Controls.Add(restartNoticeLbl);
        restartNoticeHost.Controls.Add(restartBanner);

        var pageHolder = new Panel {
            Dock = DockStyle.Fill,
            BackColor = BgSurface,
        };

        Controls.Add(contentHost);
        Controls.Add(tabBar);
        Controls.Add(footer);

        contentHost.Controls.Add(pageHolder);
        contentHost.Controls.Add(restartNoticeHost);

        // Exact 3x4 grid ordering matching original Suwayomi-Server Launcher feel
        var tabItems = new[] {
            new { Id = 0,  Title = "Veritabanı" },
            new { Id = 1,  Title = "WebView" },
            new { Id = 2,  Title = "İstekler" },
            new { Id = 3,  Title = "Veri klasörü" },
            new { Id = 4,  Title = "Güncelleme" },
            new { Id = 5,  Title = "İndirme" },
            new { Id = 6,  Title = "Yedekler" },
            new { Id = 7,  Title = "Günlükler" },
            new { Id = 8,  Title = "Eklentiler" },
            new { Id = 9,  Title = "Sunucu" },
            new { Id = 10, Title = "Cloudflare" },
            new { Id = 11, Title = "WebUI" },
        };

        var pages = new Panel[12];
        var navButtons = new Dictionary<int, TopTabButton>();

        for (int i = 0; i < 12; i++) {
            var p = pages[i] = new Panel {
                Dock = DockStyle.Fill,
                BackColor = BgSurface,
                AutoScroll = true,
                Visible = false,
            };
            pageHolder.Controls.Add(p);
        }

        Action<int> selectPage = (pageId) => {
            foreach (var kv in navButtons) {
                kv.Value.Selected = (kv.Key == pageId);
            }
            for (int i = 0; i < pages.Length; i++) {
                pages[i].Visible = (i == pageId);
                if (i == pageId) {
                    pages[i].BringToFront();
                }
            }
        };

        for (int n = 0; n < tabItems.Length; n++) {
            int id = tabItems[n].Id;
            var btn = new TopTabButton {
                Text = tabItems[n].Title,
                Dock = DockStyle.Fill,
                Font = Font,
            };
            btn.Click += (o, e) => selectPage(id);
            tabGrid.Controls.Add(btn, n % 4, n / 4);
            navButtons[id] = btn;
        }

        // Open-surface page builder helpers (zero bulky cards)
        Func<string, Label> makeSectionLabel = (text) => {
            return new Label {
                Text = text,
                Font = new Font(Font.FontFamily, 10f, FontStyle.Bold),
                ForeColor = TextPrimary,
                BackColor = BgSurface,
                Dock = DockStyle.Top,
                Height = 24,
            };
        };

        Func<string, int, Label> makeNoteLabel = (text, height) => {
            return new Label {
                Text = text,
                Font = new Font(Font.FontFamily, 8.75f, FontStyle.Regular),
                ForeColor = TextMuted,
                BackColor = BgSurface,
                Dock = DockStyle.Top,
                Height = height,
            };
        };

        Func<string, RoundedButton> makeActionBtn = (text) => {
            return new RoundedButton {
                Text = text,
                Variant = ButtonVariant.Secondary,
                Font = Font,
                Height = 30,
                Width = Math.Max(92, TextRenderer.MeasureText(text, Font).Width + 24),
                Margin = new Padding(0, 0, 8, 0),
            };
        };

        Func<string, string, string, Panel> makePathRow = (pathValue, openLabel, openDir) => {
            var row = new Panel { Height = 32, BackColor = BgSurface };
            var box = new RoundedTextBox {
                Dock = DockStyle.Fill,
                InnerText = pathValue,
                ReadOnly = true,
            };
            var openBtn = makeActionBtn(openLabel);
            openBtn.Dock = DockStyle.Right;
            openBtn.Width = Math.Max(108, TextRenderer.MeasureText(openLabel, Font).Width + 24);
            openBtn.Click += (o, e) => OpenTarget(openDir, true);
            var gap = new Panel { Dock = DockStyle.Right, Width = 8, BackColor = BgSurface };

            row.Controls.Add(box);
            row.Controls.Add(gap);
            row.Controls.Add(openBtn);
            return row;
        };

        Func<string, string, bool, DarkCheckBox> makeToggle = (key, label, defaultValue) => {
            var chk = new DarkCheckBox {
                Text = label,
                Height = 28,
                Font = Font,
            };
            settingControls.Add(chk);
            readSettingsActions.Add(() => {
                string cfg = File.Exists(ConfigPath) ? File.ReadAllText(ConfigPath) : "";
                chk.Checked = ReadBoolSetting(cfg, key, defaultValue);
            });
            applySettingsActions.Add(cfg => UpsertSetting(cfg, key, chk.Checked ? "true" : "false"));
            return chk;
        };

        Func<string, string, decimal, decimal, decimal, bool, Panel> makeNumberRow = (key, label, min, max, defVal, enforceZeroOrSix) => {
            var row = new Panel { Height = 32, BackColor = BgSurface };
            var lbl = new Label {
                Text = label,
                ForeColor = TextPrimary,
                BackColor = BgSurface,
                Dock = DockStyle.Fill,
                TextAlign = ContentAlignment.MiddleLeft,
            };
            var num = new DarkNumericBox {
                Minimum = min,
                Maximum = max,
                Dock = DockStyle.Right,
                Width = 128,
            };
            if (enforceZeroOrSix) {
                num.StepNormalizer = (prev, next) => {
                    if (next > 0 && next < 6) {
                        return prev == 0 ? 6 : (prev >= 6 ? 0 : 6);
                    }
                    return next;
                };
            }
            row.Controls.Add(lbl);
            row.Controls.Add(num);
            settingControls.Add(num);
            numericBoxes.Add(num);
            readSettingsActions.Add(() => {
                string cfg = File.Exists(ConfigPath) ? File.ReadAllText(ConfigPath) : "";
                decimal loaded = ReadDecimalSetting(cfg, key, defVal, min, max);
                if (enforceZeroOrSix && loaded > 0 && loaded < 6) {
                    loaded = 6;
                }
                num.Value = loaded;
            });
            applySettingsActions.Add(cfg => UpsertSetting(cfg, key, num.Value.ToString(CultureInfo.InvariantCulture)));
            return row;
        };

        // --- 0: Veritabanı ---
        StackTop(
            pages[0],
            makeSectionLabel("Yerel H2 veritabanı"),
            CreateSpacer(6, BgSurface),
            makePathRow(Path.Combine(data, "database.mv.db"), "Klasörü aç", data),
            CreateSpacer(16, BgSurface),
            makeToggle("useHikariConnectionPool", "HikariCP bağlantı havuzunu kullan (önerilir)", true)
        );

        // --- 1: WebView ---
        cef.Text = "Dahili WebView (KCEF) etkin";
        cef.Height = 28;
        cef.Font = Font;
        cef.Checked = ReadBoolSetting(initialCfg, "kcefEnabled", true);
        settingControls.Add(cef);
        readSettingsActions.Add(() => {
            string cfg = File.Exists(ConfigPath) ? File.ReadAllText(ConfigPath) : "";
            cef.Checked = ReadBoolSetting(cfg, "kcefEnabled", true);
        });
        applySettingsActions.Add(cfg => UpsertSetting(cfg, "kcefEnabled", cef.Checked ? "true" : "false"));
        StackTop(
            pages[1],
            makeSectionLabel("Dahili tarayıcı (KCEF)"),
            makeNoteLabel("Kaynak sayfalarını ve Cloudflare ekranlarını uygulama içinde açar.", 36),
            CreateSpacer(8, BgSurface),
            cef
        );

        // --- 2: İstekler ---
        StackTop(
            pages[2],
            makeSectionLabel("Kaynak istekleri"),
            makeNoteLabel("Aynı anda güncellenecek veya taranacak kaynak sınırı (1–20).", 34),
            CreateSpacer(10, BgSurface),
            makeNumberRow("maxSourcesInParallel", "Eşzamanlı kaynak sayısı", 1, 20, 6, false)
        );

        // --- 3: Veri klasörü ---
        StackTop(
            pages[3],
            makeSectionLabel("BetterSuwayomi veri klasörü"),
            CreateSpacer(6, BgSurface),
            makePathRow(data, "Klasörü aç", data),
            CreateSpacer(14, BgSurface),
            makeNoteLabel("Orijinal Suwayomi (%LOCALAPPDATA%\\Tachidesk) ile ortak dosya kullanılmaz.", 36)
        );

        // --- 4: Güncelleme ---
        StackTop(
            pages[4],
            makeSectionLabel("Kitaplık güncellemeleri"),
            makeNoteLabel("0 = otomatik güncelleme kapalı  ·  Açıkken en az 6 saat (maks. 168).", 34),
            CreateSpacer(10, BgSurface),
            makeNumberRow("globalUpdateInterval", "Güncelleme aralığı (saat)", 0, 168, 12, true)
        );

        // --- 5: İndirme ---
        StackTop(
            pages[5],
            makeSectionLabel("İndirilen bölümler"),
            CreateSpacer(6, BgSurface),
            makePathRow(Path.Combine(data, "downloads"), "Klasörü aç", Path.Combine(data, "downloads")),
            CreateSpacer(16, BgSurface),
            makeToggle("downloadAsCbz", "İndirilen bölümleri CBZ olarak sakla", false)
        );

        // --- 6: Yedekler ---
        StackTop(
            pages[6],
            makeSectionLabel("Otomatik yedekler"),
            CreateSpacer(6, BgSurface),
            makePathRow(Path.Combine(data, "backups"), "Klasörü aç", Path.Combine(data, "backups")),
            CreateSpacer(16, BgSurface),
            makeNumberRow("backupInterval", "Yedekleme aralığı (gün, 0 kapalı)", 0, 3650, 1, false),
            CreateSpacer(10, BgSurface),
            makeNumberRow("backupTTL", "Saklama süresi / TTL (gün)", 0, 3650, 14, false)
        );

        // --- 7: Günlükler ---
        StackTop(
            pages[7],
            makeSectionLabel("Uygulama günlükleri"),
            CreateSpacer(6, BgSurface),
            makePathRow(Path.Combine(data, "logs"), "Günlükleri aç", Path.Combine(data, "logs")),
            CreateSpacer(16, BgSurface),
            makeToggle("debugLogsEnabled", "Ayrıntılı hata ayıklama günlükleri", false)
        );

        // --- 8: Eklentiler (matches original Extension tab structure cleanly) ---
        {
            var title8 = makeSectionLabel("Eklenti depoları");
            var btnRow8 = new FlowLayoutPanel {
                Height = 38,
                BackColor = BgSurface,
                FlowDirection = FlowDirection.LeftToRight,
                WrapContents = false,
                Padding = new Padding(0, 4, 0, 4),
            };
            addRepoBtn = makeActionBtn("Ekle");
            addRepoBtn.Variant = ButtonVariant.Primary;
            addRepoBtn.Font = new Font(Font, FontStyle.Bold);
            addRepoBtn.Width = 78;

            removeRepoBtn = makeActionBtn("Kaldır");
            removeRepoBtn.Variant = ButtonVariant.Danger;
            removeRepoBtn.Width = 84;
            btnRow8.Controls.Add(addRepoBtn);
            btnRow8.Controls.Add(removeRepoBtn);

            var listHost = new Panel {
                Dock = DockStyle.Fill,
                BackColor = BgInput,
                Padding = new Padding(1),
            };
            listHost.Paint += (o, e) => {
                using (var pen = new Pen(BorderSubtle, 1f)) {
                    e.Graphics.DrawRectangle(pen, 0, 0, listHost.Width - 1, listHost.Height - 1);
                }
            };

            repos.Dock = DockStyle.Fill;
            repos.BackColor = BgInput;
            repos.ForeColor = TextPrimary;
            repos.BorderStyle = BorderStyle.None;
            repos.HorizontalScrollbar = true;
            repos.IntegralHeight = false;
            repos.DrawMode = DrawMode.OwnerDrawFixed;
            repos.ItemHeight = 26;
            repos.DrawItem += (o, e) => {
                if (e.Index < 0 || e.Index >= repos.Items.Count) {
                    return;
                }
                bool isSel = (e.State & DrawItemState.Selected) == DrawItemState.Selected;
                using (var bgBrush = new SolidBrush(isSel ? AccentSoft : BgInput)) {
                    e.Graphics.FillRectangle(bgBrush, e.Bounds);
                }
                if (isSel) {
                    using (var accentBrush = new SolidBrush(Accent)) {
                        e.Graphics.FillRectangle(accentBrush, e.Bounds.X, e.Bounds.Y + 3, 3, Math.Max(4, e.Bounds.Height - 6));
                    }
                }
                string text = repos.Items[e.Index].ToString();
                Rectangle textBounds = new Rectangle(e.Bounds.X + 8, e.Bounds.Y, Math.Max(0, e.Bounds.Width - 12), e.Bounds.Height);
                TextRenderer.DrawText(
                    e.Graphics,
                    text,
                    repos.Font,
                    textBounds,
                    isSel ? AccentHover : TextPrimary,
                    TextFormatFlags.VerticalCenter | TextFormatFlags.Left | TextFormatFlags.NoPrefix
                );
            };
            listHost.Controls.Add(repos);

            // Add Fill control first (index 0), then Top controls bottom-to-top
            pages[8].Controls.Add(listHost);
            pages[8].Controls.Add(CreateSpacer(8, BgSurface));
            btnRow8.Dock = DockStyle.Top;
            pages[8].Controls.Add(btnRow8);
            pages[8].Controls.Add(CreateSpacer(6, BgSurface));
            stores.Dock = DockStyle.Top;
            pages[8].Controls.Add(stores);
            pages[8].Controls.Add(CreateSpacer(6, BgSurface));
            pages[8].Controls.Add(title8);

            settingControls.Add(stores);
            settingControls.Add(repos);

            Action loadReposFromConfig = () => {
                repos.Items.Clear();
                string cfg = File.Exists(ConfigPath) ? File.ReadAllText(ConfigPath) : "";
                var block = Regex.Match(cfg, @"(?ms)^[ \t]*server\.extensionStores[ \t]*=[ \t]*\[.*?\]").Value;
                foreach (Match m in Regex.Matches(block, "\"([^\"]+)\"")) {
                    repos.Items.Add(m.Groups[1].Value);
                }
                RefreshRepoScrollWidth();
            };

            Action tryAddRepo = () => {
                string u = stores.InnerText.Trim();
                if (!Uri.IsWellFormedUriString(u, UriKind.Absolute) || !u.StartsWith("https://") || u.Contains("\"") || u.Contains("\\")) {
                    SetStatus("Geçerli ve tırnak/ters eğik çizgi içermeyen bir HTTPS adresi girin.");
                    return;
                }
                if (!repos.Items.Contains(u)) {
                    repos.Items.Add(u);
                    RefreshRepoScrollWidth();
                }
                stores.InnerText = "";
                SetStatus("Depo listeye eklendi.");
            };

            Action tryRemoveRepo = () => {
                if (repos.SelectedIndex >= 0 && state == ServerState.Stopped) {
                    repos.Items.RemoveAt(repos.SelectedIndex);
                    RefreshRepoScrollWidth();
                }
            };

            stores.Inner.TextChanged += (o, e) => {
                addRepoBtn.Enabled = state == ServerState.Stopped && stores.InnerText.Trim().Length > 0;
            };
            stores.Inner.KeyDown += (o, e) => {
                if (e.KeyCode == Keys.Enter && state == ServerState.Stopped) {
                    e.SuppressKeyPress = true;
                    tryAddRepo();
                }
            };
            repos.SelectedIndexChanged += (o, e) => {
                removeRepoBtn.Enabled = state == ServerState.Stopped && repos.SelectedIndex >= 0;
            };
            repos.KeyDown += (o, e) => {
                if (e.KeyCode == Keys.Delete && state == ServerState.Stopped) {
                    e.SuppressKeyPress = true;
                    tryRemoveRepo();
                }
            };
            addRepoBtn.Click += (o, e) => tryAddRepo();
            removeRepoBtn.Click += (o, e) => tryRemoveRepo();
            loadReposFromConfig();
        }

        // --- 9: Sunucu (default) ---
        {
            var urlRow = new Panel { Height = 32, BackColor = BgSurface };
            var urlBox = new RoundedTextBox {
                Dock = DockStyle.Fill,
                InnerText = url,
                ReadOnly = true,
            };
            var copyBtn = makeActionBtn("Kopyala");
            copyBtn.Dock = DockStyle.Right;
            copyBtn.Width = 92;
            copyBtn.Click += (o, e) => {
                try {
                    Clipboard.SetText(url);
                    SetStatus("Adres panoya kopyalandı.");
                } catch { }
            };
            urlRow.Controls.Add(urlBox);
            urlRow.Controls.Add(new Panel { Dock = DockStyle.Right, Width = 8, BackColor = BgSurface });
            urlRow.Controls.Add(copyBtn);

            var quickFlow = new FlowLayoutPanel {
                Height = 34,
                BackColor = BgSurface,
                FlowDirection = FlowDirection.LeftToRight,
                WrapContents = false,
            };
            var quickDataBtn = makeActionBtn("Veri klasörünü aç");
            var quickLogBtn = makeActionBtn("Günlükleri aç");
            quickDataBtn.Click += (o, e) => OpenTarget(data, true);
            quickLogBtn.Click += (o, e) => OpenTarget(Path.Combine(data, "logs"), true);
            quickFlow.Controls.Add(quickDataBtn);
            quickFlow.Controls.Add(quickLogBtn);

            StackTop(
                pages[9],
                makeSectionLabel("Sunucu bağlantısı"),
                makeNoteLabel("127.0.0.1:24567  ·  4 GB Java sınırı  ·  Orijinal Suwayomi ayrı", 24),
                CreateSpacer(8, BgSurface),
                urlRow,
                CreateSpacer(16, BgSurface),
                quickFlow
            );
        }

        // --- 10: Cloudflare ---
        {
            var cfFlow = new FlowLayoutPanel {
                Height = 34,
                BackColor = BgSurface,
                FlowDirection = FlowDirection.LeftToRight,
                WrapContents = false,
            };
            var cfOpenBtn = makeActionBtn("Kaynakları tara");
            cfOpenBtn.Variant = ButtonVariant.Primary;
            cfOpenBtn.Font = new Font(Font, FontStyle.Bold);
            var webViewLinkBtn = makeActionBtn("WebView ayarları");
            webViewLinkBtn.Click += (o, e) => selectPage(1);
            cfOpenBtn.Click += (o, e) => {
                if (state == ServerState.Running) {
                    OpenTarget(cloudflareUrl, false);
                } else {
                    SetStatus("Önce sunucuyu başlatın.");
                }
            };
            cfFlow.Controls.Add(cfOpenBtn);
            cfFlow.Controls.Add(webViewLinkBtn);

            StackTop(
                pages[10],
                makeSectionLabel("Cloudflare doğrulaması"),
                makeNoteLabel("Kaynakları dahili WebView içinde açıp geçilen çerezleri kaydeder.", 36),
                CreateSpacer(10, BgSurface),
                cfFlow
            );
        }

        // --- 11: WebUI ---
        browser.Text = "Sunucu hazır olunca tarayıcıda otomatik aç";
        browser.Height = 28;
        browser.Font = Font;
        browser.Checked = !File.Exists(Path.Combine(data, "no-browser"));
        settingControls.Add(browser);
        StackTop(
            pages[11],
            makeSectionLabel("Web arayüzü"),
            makeNoteLabel("BetterSuwayomi · Yerel WebUI başlangıç davranışı.", 24),
            CreateSpacer(10, BgSurface),
            browser
        );

        // Load initial settings safely
        foreach (var reader in readSettingsActions) {
            reader();
        }
        selectPage(9);
        ApplyState(ServerState.Stopped, "Hazır");

        // System tray
        tray.Icon = Icon;
        tray.Text = "BetterSuwayomi";
        tray.DoubleClick += (o, e) => OpenBrowser();

        var menu = new ContextMenuStrip {
            Renderer = new DarkTrayRenderer(),
            ShowImageMargin = false,
        };
        menu.Items.Add("Tarayıcıda Aç", null, (o, e) => OpenBrowser());
        menu.Items.Add("Cloudflare", null, (o, e) => {
            if (state == ServerState.Running) {
                OpenTarget(cloudflareUrl, false);
            } else {
                ShowMain();
            }
        });
        menu.Items.Add("Başlatıcıyı Göster", null, (o, e) => ShowMain());
        menu.Items.Add(new ToolStripSeparator());
        menu.Items.Add("Durdur ve Çık", null, (o, e) => StopServer(true));
        tray.ContextMenuStrip = menu;

        FormClosing += (o, e) => {
            if (appExiting) {
                return;
            }
            if (server != null && !server.HasExited) {
                if (e.CloseReason == CloseReason.UserClosing) {
                    e.Cancel = true;
                    Hide();
                } else {
                    try { File.WriteAllText(StopFile, "stop"); } catch { }
                    try { server.WaitForExit(10000); } catch { }
                }
            }
        };
        FormClosed += (o, e) => tray.Dispose();

        ResumeLayout(true);
        PerformLayout();

        if (check) {
            Shown += (o, e) => StartServer(true);
        }
    }

    async Task<bool> StopRunningServerProcess() {
        if (state == ServerState.Stopping) {
            return false;
        }
        ApplyState(ServerState.Stopping, "Sunucu kapatılıyor…");
        try {
            if (server != null && !server.HasExited) {
                try { File.WriteAllText(StopFile, "stop"); } catch { }
                for (int i = 0; i < 100 && server != null && !server.HasExited; i++) {
                    await Task.Delay(200);
                }
                if (server != null && !server.HasExited) {
                    ShowMain();
                    var res = MessageBox.Show(
                        "Sunucu normal süre içinde kapanmadı. Zorla sonlandırılsın mı?",
                        "BetterSuwayomi",
                        MessageBoxButtons.YesNo,
                        MessageBoxIcon.Warning
                    );
                    if (res == DialogResult.Yes) {
                        try { server.Kill(); server.WaitForExit(5000); } catch { }
                    } else {
                        ApplyState(ServerState.Running, "Sunucu hâlâ çalışıyor (kapanış bekliyor).");
                        return false;
                    }
                }
            }
            return true;
        } catch (Exception ex) {
            SetStatus("Durdurma hatası: " + ex.Message);
            return false;
        }
    }

    async void StopServer(bool exitApp) {
        if (state == ServerState.Stopping) {
            return;
        }
        if (await StopRunningServerProcess()) {
            server = null;
            tray.Visible = false;
            ApplyState(ServerState.Stopped, "Sunucu durduruldu.");
            if (exitApp) {
                appExiting = true;
                Close();
            }
        }
    }

    async void RestartServer() {
        if (state != ServerState.Running) {
            return;
        }
        if (await StopRunningServerProcess()) {
            server = null;
            tray.Visible = false;
            ApplyState(ServerState.Stopped, "Yeniden başlatılıyor…");
            StartServer(isCheckMode);
        }
    }

    async Task<bool> ProbeServerAsync() {
        var req = WebRequest.CreateHttp(url);
        req.Proxy = null;
        req.Timeout = 2000;
        using (var cts = new CancellationTokenSource(2000))
        using (cts.Token.Register(() => { try { req.Abort(); } catch { } })) {
            try {
                using (var resp = await req.GetResponseAsync()) {
                    string ct = resp.ContentType ?? "";
                    return ct.IndexOf("text/html", StringComparison.OrdinalIgnoreCase) >= 0;
                }
            } catch (WebException) {
                return false;
            }
        }
    }

    async void StartServer(bool check) {
        if (state != ServerState.Stopped) {
            if (state == ServerState.Running) {
                OpenBrowser();
                Hide();
            }
            return;
        }

        Process proc = null;
        try {
            if (IPGlobalProperties.GetIPGlobalProperties().GetActiveTcpListeners().Any(p => p.Port == 24567)) {
                throw new Exception("24567 portu zaten kullanımda.");
            }

            string javaExe = ResolveJavaExecutable();
            if (javaExe == null) {
                throw new Exception("Java 25 (javaw.exe) bulunamadı. JAVA_HOME veya PATH ayarlayın.");
            }

            foreach (var numBox in numericBoxes) {
                numBox.CommitPendingInput();
            }

            Directory.CreateDirectory(data);
            SyncBundledWebUI();
            var lines = repos.Items.Cast<string>().Select(l => l.Trim()).Where(l => l.Length > 0).Distinct().ToArray();
            foreach (string line in lines) {
                if (!Uri.IsWellFormedUriString(line, UriKind.Absolute) || !line.StartsWith("https://") || line.Contains("\"") || line.Contains("\\")) {
                    throw new Exception("Geçersiz depo adresi: " + line);
                }
            }

            // Re-read config fresh on start so changes made via WebUI during prior session are preserved.
            string cfg = File.Exists(ConfigPath) ? File.ReadAllText(ConfigPath) : "";
            foreach (var apply in applySettingsActions) {
                cfg = apply(cfg);
            }
            cfg = UpsertExtensionStores(cfg, lines);
            cfg = UpsertSetting(cfg, "ip", "\"127.0.0.1\"");
            cfg = UpsertSetting(cfg, "port", "24567");
            cfg = UpsertSetting(cfg, "webUIEnabled", "true");
            cfg = UpsertSetting(cfg, "webUIFlavor", "CUSTOM");
            cfg = UpsertSetting(cfg, "initialOpenInBrowserEnabled", "false");
            cfg = UpsertSetting(cfg, "systemTrayEnabled", "false");

            File.WriteAllText(ConfigPath + ".new", cfg, new UTF8Encoding(false));
            if (File.Exists(ConfigPath)) {
                File.Replace(ConfigPath + ".new", ConfigPath, ConfigPath + ".previous");
            } else {
                File.Move(ConfigPath + ".new", ConfigPath);
            }

            var pref = Path.Combine(data, "no-browser");
            if (!browser.Checked) {
                File.WriteAllText(pref, "1");
            } else if (File.Exists(pref)) {
                File.Delete(pref);
            }

            if (File.Exists(StopFile)) {
                File.Delete(StopFile);
            }

            ApplyState(ServerState.Starting, "Sunucu başlatılıyor…");

            proc = Process.Start(new ProcessStartInfo(
                javaExe,
                "-Xms64m -Xmx4G -XX:ActiveProcessorCount=2 -XX:+UseSerialGC -XX:MinHeapFreeRatio=10 -XX:MaxHeapFreeRatio=25 -XX:+ShrinkHeapInSteps --add-exports=java.desktop/sun.awt=ALL-UNNAMED -cp \".;lib/*\" DesktopServer"
            ) {
                WorkingDirectory = Path.Combine(Application.StartupPath, "bin"),
                UseShellExecute = false,
                CreateNoWindow = true,
            });
            if (proc == null) {
                throw new Exception("Java süreci başlatılamadı.");
            }
            server = proc;
            tray.Visible = true;
            try {
                if (!proc.HasExited) {
                    proc.PriorityClass = ProcessPriorityClass.BelowNormal;
                }
            } catch { }

            while (!proc.HasExited) {
                if (!ReferenceEquals(server, proc)) {
                    return;
                }
                if (state == ServerState.Starting) {
                    if (await ProbeServerAsync()) {
                        if (ReferenceEquals(server, proc) && !proc.HasExited && state == ServerState.Starting) {
                            ApplyState(ServerState.Running, "Sunucu çalışıyor (http://127.0.0.1:24567)");
                            if (browser.Checked && !check) {
                                OpenBrowser();
                            }
                            Hide();
                        }
                    }
                }
                if (check && File.Exists(StopFile) && state != ServerState.Stopping) {
                    StopServer(true);
                    return;
                }
                await Task.Delay(650);
            }

            if (!ReferenceEquals(server, proc)) {
                return;
            }
            bool wasStopping = state == ServerState.Stopping;
            server = null;
            tray.Visible = false;
            ApplyState(ServerState.Stopped, wasStopping ? "Sunucu durduruldu." : "Sunucu beklenmedik şekilde durdu. Günlükleri kontrol edin.");
            if (!wasStopping) {
                ShowMain();
                if (check) {
                    appExiting = true;
                    Close();
                }
            }
        } catch (Exception ex) {
            if (proc == null || ReferenceEquals(server, proc)) {
                server = null;
                tray.Visible = false;
                ApplyState(ServerState.Stopped, ex.Message);
                ShowMain();
                if (check) {
                    appExiting = true;
                    Close();
                }
            }
        }
    }

    [STAThread]
    static void Main(string[] args) {
        try { SetProcessDPIAware(); } catch { }
        bool first;
        using (var mutex = new Mutex(true, @"Local\BetterSuwayomiDesktopLauncher", out first)) {
            if (!first) {
                MessageBox.Show("BetterSuwayomi zaten çalışıyor. Sistem tepsisindeki simgeyi kullanın.", "BetterSuwayomi", MessageBoxButtons.OK, MessageBoxIcon.Information);
                return;
            }
            Application.EnableVisualStyles();
            Application.SetCompatibleTextRenderingDefault(false);
            Application.Run(new Launcher(args.Contains("--check")));
        }
    }
}
