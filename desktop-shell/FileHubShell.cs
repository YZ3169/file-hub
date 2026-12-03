using System;
using System.Diagnostics;
using System.Drawing;
using System.Drawing.Text;
using System.IO;
using System.Net;
using System.Runtime.InteropServices;
using System.Threading;
using System.Threading.Tasks;
using System.Text;
using System.Windows.Forms;
using Microsoft.Win32;
using Microsoft.Web.WebView2.Core;
using Microsoft.Web.WebView2.WinForms;

namespace FileHubShell
{
    internal static class Program
    {
        internal static string WindowTitle { get { return Remote ? "FileHub 联机版" : "FileHub"; } }
        internal const int AppPort = 18080;
        internal static string AppUrl = "http://127.0.0.1:" + AppPort;
        internal static bool Remote;
        internal static readonly string ClientDir = Path.Combine(
                Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "FileHubClient");
        internal static readonly string UserConfig = Path.Combine(ClientDir, "server.url");

        internal static bool TryServer(string value, out Uri uri)
        {
            return Uri.TryCreate(value.Trim(), UriKind.Absolute, out uri)
                    && (uri.Scheme == Uri.UriSchemeHttp || uri.Scheme == Uri.UriSchemeHttps)
                    && uri.Host.Length > 0 && uri.UserInfo.Length == 0
                    && uri.AbsolutePath == "/" && uri.Query.Length == 0 && uri.Fragment.Length == 0;
        }

        private static void ReadServer()
        {
            string bundled = Path.Combine(AppDomain.CurrentDomain.BaseDirectory, "server.url");
#if ONLINE_CLIENT
            Remote = true;
#else
            // The installed standalone edition keeps its own backend and profile.
            Remote = File.Exists(bundled) || (!File.Exists(Path.Combine(
                    AppDomain.CurrentDomain.BaseDirectory, "FileHubBackend.exe")) && File.Exists(UserConfig));
#endif
            if (!Remote) return;
            AppUrl = null;
            ServicePointManager.SecurityProtocol |= SecurityProtocolType.Tls12;
            string config = bundled;
            if (File.Exists(UserConfig))
            {
                if (!File.Exists(bundled)
                        || string.Equals(Path.GetFullPath(UserConfig), Path.GetFullPath(bundled), StringComparison.OrdinalIgnoreCase)
                        || File.GetLastWriteTimeUtc(UserConfig) >= File.GetLastWriteTimeUtc(bundled))
                {
                    config = UserConfig;
                }
            }
            try
            {
                Uri uri;
                if (File.Exists(config) && TryServer(File.ReadAllText(config), out uri))
                    AppUrl = uri.GetLeftPart(UriPartial.Authority);
            }
            catch (IOException) { }
            catch (UnauthorizedAccessException) { }
        }

        private static Mutex instanceMutex;

        [STAThread]
        private static void Main(string[] args)
        {
            ReadServer();
            bool startMinimized = false;
            if (args != null)
            {
                foreach (string arg in args)
                {
                    if (string.Equals(arg, "--minimized", StringComparison.OrdinalIgnoreCase))
                    {
                        startMinimized = true;
                        break;
                    }
                }
            }

            bool createdNew;
            instanceMutex = new Mutex(true, Remote ? "Local\\FileHubClient_SingleInstance" : "Local\\FileHubShell_SingleInstance", out createdNew);
            if (!createdNew)
            {
                ActivateExistingWindow();
                return;
            }

            Application.EnableVisualStyles();
            Application.SetCompatibleTextRenderingDefault(false);
            Application.SetUnhandledExceptionMode(UnhandledExceptionMode.CatchException);
            Application.ThreadException += delegate(object sender, ThreadExceptionEventArgs e)
            {
                MainForm.Log("ui exception: " + e.Exception);
            };
            AppDomain.CurrentDomain.UnhandledException += delegate(object sender, UnhandledExceptionEventArgs e)
            {
                MainForm.Log("unhandled exception: " + e.ExceptionObject);
            };
            Application.Run(new MainForm(startMinimized));
            GC.KeepAlive(instanceMutex);
        }

        [DllImport("user32.dll", CharSet = CharSet.Unicode)]
        private static extern IntPtr FindWindow(string lpClassName, string lpWindowName);

        [DllImport("user32.dll")]
        private static extern bool ShowWindow(IntPtr hWnd, int nCmdShow);

        [DllImport("user32.dll")]
        private static extern bool SetForegroundWindow(IntPtr hWnd);

        private static void ActivateExistingWindow()
        {
            IntPtr handle = FindWindow(null, WindowTitle);
            if (handle != IntPtr.Zero)
            {
                ShowWindow(handle, 9); // SW_RESTORE
                SetForegroundWindow(handle);
            }
        }
    }

    internal sealed class MainForm : Form
    {
        private readonly WebView2 webView;
        private readonly Label loadingLabel;
        private readonly FlowLayoutPanel recoveryActions = new FlowLayoutPanel();
        private readonly System.Windows.Forms.Timer healthTimer = new System.Windows.Forms.Timer();
        private bool checkingHealth;
        private NotifyIcon trayIcon;
        private Process backend;
        private bool ownBackend;
        private bool exiting;
        private bool webReady;
        private string dataDir;
        private readonly bool startMinimized;

        public MainForm(bool startMinimized)
        {
            this.startMinimized = startMinimized;
            Text = Program.WindowTitle;
            StartPosition = FormStartPosition.CenterScreen;

            Rectangle workArea = Screen.PrimaryScreen.WorkingArea;
            Width = Math.Min(1280, workArea.Width - 80);
            Height = Math.Min(860, workArea.Height - 80);
            MinimumSize = new Size(900, 600);
            BackColor = Color.FromArgb(23, 23, 31);
            Icon = LoadAppIcon();
            if (startMinimized)
            {
                Opacity = 0;
                ShowInTaskbar = false;
            }

            loadingLabel = new Label();
            loadingLabel.Text = ShellUi.T("正在启动 FileHub...", "Starting FileHub...");
            loadingLabel.ForeColor = Color.White;
            loadingLabel.BackColor = Color.Transparent;
            loadingLabel.Dock = DockStyle.Fill;
            loadingLabel.TextAlign = ContentAlignment.MiddleCenter;
            loadingLabel.Font = ShellUi.Font(12F);
            Controls.Add(loadingLabel);

            webView = new WebView2();
            webView.Dock = DockStyle.Fill;
            webView.Visible = false;
            Controls.Add(webView);

            if (Program.Remote)
            {
                recoveryActions.Dock = DockStyle.Bottom;
                recoveryActions.Height = 80;
                recoveryActions.Visible = false;
                recoveryActions.Padding = new Padding(24, 8, 0, 0);
                Button retry = new Button { Text = "重新连接", AutoSize = true };
                Button change = new Button { Text = "修改服务器地址…", AutoSize = true };
                retry.Click += delegate { NavigateRemote(); };
                change.Click += delegate { ChangeServer(); };
                recoveryActions.Controls.Add(retry);
                recoveryActions.Controls.Add(change);
                Controls.Add(recoveryActions);
                healthTimer.Interval = 15000;
                healthTimer.Tick += CheckRemoteHealth;
            }
            CreateTrayIcon();

            Shown += OnShown;
            FormClosing += OnFormClosing;
            FormClosed += OnFormClosed;
        }

        private Icon LoadAppIcon()
        {
            try
            {
                Icon icon = Icon.ExtractAssociatedIcon(Application.ExecutablePath);
                if (icon == null)
                {
                    string backendExe = Path.Combine(AppDomain.CurrentDomain.BaseDirectory, "FileHubBackend.exe");
                    icon = File.Exists(backendExe) ? Icon.ExtractAssociatedIcon(backendExe) : null;
                }
                return icon != null ? icon : SystemIcons.Application;
            }
            catch (Exception)
            {
                return SystemIcons.Application;
            }
        }

        private void CreateTrayIcon()
        {
            trayIcon = new NotifyIcon();
            trayIcon.Icon = Icon;
            trayIcon.Text = "FileHub";
            trayIcon.Visible = true;

            ContextMenuStrip menu = new ContextMenuStrip();
            // 系统默认字体不一定含中文字形：英文/精简版 Windows 上会显示方块。
            // 显式指定一个确定存在的中文字体（或按语言回退英文文案）。
            menu.Font = ShellUi.Font(9F);
            menu.Items.Add(ShellUi.T("打开 FileHub", "Open FileHub"), null,
                    delegate { RestoreFromTray(); });
            menu.Items.Add(ShellUi.T("复制访问地址", "Copy URL"), null,
                    delegate { CopyAppUrl(); });
            if (Program.Remote)
                menu.Items.Add("修改服务器地址…", null, delegate { RestoreFromTray(); ChangeServer(); });
            else
                menu.Items.Add(ShellUi.T("打开数据目录", "Open data folder"), null, delegate { OpenDataDir(); });

            ToolStripMenuItem autoStartItem = new ToolStripMenuItem(
                    ShellUi.T("开机自启动", "Start on login"));
            autoStartItem.Checked = IsAutoStartEnabled();
            autoStartItem.Click += delegate
            {
                bool next = !autoStartItem.Checked;
                if (SetAutoStart(next))
                {
                    autoStartItem.Checked = IsAutoStartEnabled();
                }
            };
            menu.Items.Add(autoStartItem);

            menu.Items.Add(new ToolStripSeparator());
            menu.Items.Add(ShellUi.T("退出", "Exit"), null, delegate { ExitApplication(); });
            trayIcon.ContextMenuStrip = menu;
            trayIcon.DoubleClick += delegate { RestoreFromTray(); };
        }

        private const string AutoStartRegPath = @"Software\Microsoft\Windows\CurrentVersion\Run";
        private static string AutoStartValueName { get { return Program.Remote ? "FileHubClient" : "FileHub"; } }

        private void CopyAppUrl()
        {
            try
            {
                Clipboard.SetText(Program.AppUrl);
                if (trayIcon != null)
                {
                    trayIcon.ShowBalloonTip(
                            2000,
                            Program.WindowTitle,
                            ShellUi.T("已复制访问地址：", "Copied URL: ") + Program.AppUrl,
                            ToolTipIcon.Info);
                }
            }
            catch (Exception ex)
            {
                Log("copy url failed: " + ex.Message);
            }
        }

        private static bool IsAutoStartEnabled()
        {
            try
            {
                using (RegistryKey key = Registry.CurrentUser.OpenSubKey(AutoStartRegPath, false))
                {
                    object val = key != null ? key.GetValue(AutoStartValueName) : null;
                    return val != null && !string.IsNullOrEmpty(val.ToString());
                }
            }
            catch
            {
                return false;
            }
        }

        private static bool SetAutoStart(bool enable)
        {
            try
            {
                using (RegistryKey key = Registry.CurrentUser.OpenSubKey(AutoStartRegPath, true))
                {
                    if (key == null)
                    {
                        return false;
                    }
                    if (enable)
                    {
                        key.SetValue(AutoStartValueName,
                                "\"" + Application.ExecutablePath + "\" --minimized");
                    }
                    else
                    {
                        key.DeleteValue(AutoStartValueName, false);
                    }
                    return true;
                }
            }
            catch (Exception ex)
            {
                Log("toggle autostart failed: " + ex.Message);
                return false;
            }
        }

        private async void OnShown(object sender, EventArgs e)
        {
            if (startMinimized)
            {
                Hide();
                ShowInTaskbar = false;
                Opacity = 1;
            }
            try
            {
                Log("shell starting, url=" + Program.AppUrl);
                dataDir = GetDataDir();
                Directory.CreateDirectory(dataDir);
                string webviewDir = Path.Combine(dataDir, "webview2");
                Directory.CreateDirectory(webviewDir);

                if (!Program.Remote)
                {
                    if (!IsServerUp(Program.AppUrl)) StartBackend();
                    string waitError = await WaitForServerAsync(TimeSpan.FromSeconds(90));
                    if (waitError != null)
                    {
                        ShowStartupError(waitError);
                        return;
                    }
                }

                try
                {
                    await InitWebViewAsync(webviewDir);
                }
                catch (WebView2RuntimeNotFoundException)
                {
                    ShowStartupError(ShellUi.T(
                            "未找到 Microsoft Edge WebView2 运行时。"
                                    + "Windows 11 一般自带；精简版系统或部分 Windows 10 需要先安装：\n"
                                    + "https://developer.microsoft.com/microsoft-edge/webview2/",
                            "Microsoft Edge WebView2 Runtime was not found. "
                                    + "Windows 11 usually includes it; slim or older Windows 10 "
                                    + "builds need to install it first:\n"
                                    + "https://developer.microsoft.com/microsoft-edge/webview2/"));
                    return;
                }
                webReady = true;
                if (Program.Remote)
                {
                    NavigateRemote();
                    return;
                }
                webView.Visible = true;
                webView.BringToFront();
                loadingLabel.Visible = false;
                Log("shell ready");
            }
            catch (Exception ex)
            {
                Log("startup failed: " + ex);
                ShowStartupError(ex.Message);
            }
        }

        private async Task InitWebViewAsync(string userDataFolder)
        {
            CoreWebView2Environment environment =
                    await CoreWebView2Environment.CreateAsync(null, userDataFolder, null);
            await webView.EnsureCoreWebView2Async(environment);

            CoreWebView2 core = webView.CoreWebView2;
            core.Settings.AreDevToolsEnabled = false;
            core.Settings.IsStatusBarEnabled = false;
            core.Settings.AreDefaultContextMenusEnabled = true;
            core.Settings.IsZoomControlEnabled = true;
            core.Settings.IsWebMessageEnabled = !Program.Remote;

            core.NavigationStarting += OnNavigationStarting;
            core.NewWindowRequested += OnNewWindowRequested;
            if (Program.Remote)
                core.NavigationCompleted += OnRemoteNavigationCompleted;
            else
            {
                core.WebMessageReceived += OnWebMessageReceived;
                core.Navigate(Program.AppUrl);
            }
        }

        private void OnWebMessageReceived(object sender, CoreWebView2WebMessageReceivedEventArgs e)
        {
            if (Program.Remote || !IsAppUri(e.Source)) return;
            string msg = e.WebMessageAsJson;
            if (msg == null || !msg.Contains("\"pickFolder\""))
            {
                return;
            }
            BeginInvoke(new MethodInvoker(delegate
            {
                using (FolderBrowserDialog dlg = new FolderBrowserDialog())
                {
                    dlg.Description = ShellUi.T(
                            "选择要自动备份同步到 FileHub 的本地目录",
                            "Select a local folder to sync with FileHub");
                    dlg.ShowNewFolderButton = true;
                    if (dlg.ShowDialog(this) == DialogResult.OK && !string.IsNullOrEmpty(dlg.SelectedPath))
                    {
                        string selectedPath = dlg.SelectedPath;
                        string currentDataDir = dataDir != null ? dataDir : GetDataDir();
                        Task.Run(delegate
                        {
                            string payload = RequestShellFolderGrant(currentDataDir, selectedPath);
                            try
                            {
                                BeginInvoke(new MethodInvoker(delegate
                                {
                                    if (!exiting && !IsDisposed && webView != null && webView.CoreWebView2 != null)
                                    {
                                        webView.CoreWebView2.PostWebMessageAsJson(payload);
                                    }
                                }));
                            }
                            catch (Exception)
                            {
                                // 窗口正在关闭，忽略回调
                            }
                        });
                    }
                }
            }));
        }

        private static string RequestShellFolderGrant(string baseDataDir, string selectedPath)
        {
            try
            {
                string secretPath = Path.Combine(baseDataDir, "desktop-shell.secret");
                if (!File.Exists(secretPath))
                {
                    return "{\"type\":\"pickedFolder\",\"error\":" + EscapeJsonString(ShellUi.T(
                            "未找到本机桌面授权凭据，请重启 FileHub 后重试",
                            "Desktop shell credential was not found. Please restart FileHub.")) + "}";
                }
                string secret = File.ReadAllText(secretPath, Encoding.UTF8).Trim();
                if (string.IsNullOrEmpty(secret))
                {
                    return "{\"type\":\"pickedFolder\",\"error\":" + EscapeJsonString(ShellUi.T(
                            "本机桌面授权凭据为空，请重启 FileHub 后重试",
                            "Desktop shell credential is empty. Please restart FileHub.")) + "}";
                }

                HttpWebRequest request = (HttpWebRequest)WebRequest.Create(
                        Program.AppUrl + "/api/desktop/sync/shell-grant");
                request.Method = "POST";
                request.Proxy = null;
                request.Timeout = 5000;
                request.ReadWriteTimeout = 5000;
                request.KeepAlive = false;
                request.ContentType = "application/json; charset=utf-8";
                request.Headers["X-Desktop-Shell-Secret"] = secret;
                byte[] bodyBytes = Encoding.UTF8.GetBytes("{\"localDir\":" + EscapeJsonString(selectedPath) + "}");
                request.ContentLength = bodyBytes.Length;
                using (Stream reqStream = request.GetRequestStream())
                {
                    reqStream.Write(bodyBytes, 0, bodyBytes.Length);
                }
                using (HttpWebResponse response = (HttpWebResponse)request.GetResponse())
                using (StreamReader reader = new StreamReader(response.GetResponseStream(), Encoding.UTF8))
                {
                    string responseBody = reader.ReadToEnd();
                    return "{\"type\":\"pickedFolder\",\"result\":" + responseBody + "}";
                }
            }
            catch (WebException ex)
            {
                if (ex.Response != null)
                {
                    try
                    {
                        using (StreamReader reader = new StreamReader(ex.Response.GetResponseStream(), Encoding.UTF8))
                        {
                            string errBody = reader.ReadToEnd();
                            if (!string.IsNullOrEmpty(errBody) && errBody.TrimStart().StartsWith("{"))
                            {
                                return "{\"type\":\"pickedFolder\",\"result\":" + errBody + "}";
                            }
                        }
                    }
                    catch (Exception)
                    {
                    }
                }
                return "{\"type\":\"pickedFolder\",\"error\":" + EscapeJsonString(ex.Message) + "}";
            }
            catch (Exception ex)
            {
                return "{\"type\":\"pickedFolder\",\"error\":" + EscapeJsonString(ex.Message) + "}";
            }
        }

        private static string EscapeJsonString(string value)
        {
            if (value == null)
            {
                return "null";
            }
            StringBuilder sb = new StringBuilder(value.Length + 8);
            sb.Append('"');
            foreach (char ch in value)
            {
                switch (ch)
                {
                    case '\\': sb.Append("\\\\"); break;
                    case '"': sb.Append("\\\""); break;
                    case '\r': sb.Append("\\r"); break;
                    case '\n': sb.Append("\\n"); break;
                    case '\t': sb.Append("\\t"); break;
                    default:
                        if (ch < 0x20)
                        {
                            sb.AppendFormat("\\u{0:X4}", (int)ch);
                        }
                        else
                        {
                            sb.Append(ch);
                        }
                        break;
                }
            }
            sb.Append('"');
            return sb.ToString();
        }

        private void NavigateRemote()
        {
            if (!webReady || exiting) return;
            healthTimer.Stop();
            if (Program.AppUrl == null)
            {
                ShowOffline();
                return;
            }
            loadingLabel.Text = "正在连接服务器…";
            loadingLabel.Visible = true;
            webView.Visible = false;
            recoveryActions.Visible = false;
            webView.CoreWebView2.Navigate(Program.AppUrl);
        }

        private void OnRemoteNavigationCompleted(object sender, CoreWebView2NavigationCompletedEventArgs e)
        {
            if (exiting || e.WebErrorStatus == CoreWebView2WebErrorStatus.OperationCanceled) return;
            if (!e.IsSuccess || e.HttpStatusCode >= 400)
            {
                ShowOffline();
                return;
            }
            loadingLabel.Visible = false;
            recoveryActions.Visible = false;
            webView.Visible = true;
            webView.BringToFront();
            healthTimer.Start();
        }

        private async void CheckRemoteHealth(object sender, EventArgs e)
        {
            if (checkingHealth || exiting) return;
            checkingHealth = true;
            string url = Program.AppUrl;
            try
            {
                bool online = await Task.Run(() => IsServerUp(url));
                if (!online && !exiting && url == Program.AppUrl) ShowOffline();
            }
            finally { checkingHealth = false; }
        }

        private void ShowOffline()
        {
            healthTimer.Stop();
            webView.Visible = false;
            loadingLabel.Visible = true;
            loadingLabel.Text = Program.AppUrl == null ? "请设置 FileHub 服务器地址。"
                    : "暂时无法连接服务器\n\n请确认网络连接，或稍后重新连接。";
            recoveryActions.Visible = true;
            recoveryActions.BringToFront();
        }

        private void ChangeServer()
        {
            using (Form dialog = new Form())
            {
                dialog.Text = "修改服务器地址";
                dialog.StartPosition = FormStartPosition.CenterParent;
                dialog.FormBorderStyle = FormBorderStyle.FixedDialog;
                dialog.MaximizeBox = dialog.MinimizeBox = false;
                dialog.ClientSize = new Size(440, 114);
                Label label = new Label { Text = "FileHub 服务网址", Left = 12, Top = 12, AutoSize = true };
                TextBox input = new TextBox { Text = Program.AppUrl ?? "", Left = 12, Top = 34, Width = 416 };
                Button save = new Button { Text = "保存并连接", Left = 322, Top = 72, Width = 106 };
                dialog.Controls.AddRange(new Control[] { label, input, save });
                dialog.AcceptButton = save;
                save.Click += delegate
                {
                    Uri uri;
                    if (!Program.TryServer(input.Text, out uri))
                    {
                        MessageBox.Show(dialog, "请输入完整的 HTTP 或 HTTPS 服务地址，仅包含主机和可选端口。");
                        return;
                    }
                    try
                    {
                        Directory.CreateDirectory(Program.ClientDir);
                        string address = uri.GetLeftPart(UriPartial.Authority);
                        File.WriteAllText(Program.UserConfig, address, new UTF8Encoding(false));
                        Program.AppUrl = address;
                        dialog.DialogResult = DialogResult.OK;
                    }
                    catch (Exception ex) { MessageBox.Show(dialog, "保存地址失败：" + ex.Message); }
                };
                if (dialog.ShowDialog(this) == DialogResult.OK) NavigateRemote();
            }
        }

        private void OnNavigationStarting(object sender, CoreWebView2NavigationStartingEventArgs e)
        {
            if (IsAppUri(e.Uri))
            {
                return;
            }
            e.Cancel = true;
            OpenExternal(e.Uri);
        }

        private void OnNewWindowRequested(object sender, CoreWebView2NewWindowRequestedEventArgs e)
        {
            e.Handled = true;
            if (IsAppUri(e.Uri))
            {
                webView.CoreWebView2.Navigate(e.Uri);
            }
            else
            {
                OpenExternal(e.Uri);
            }
        }

        private static bool IsAppUri(string uri)
        {
            if (uri == null)
            {
                return false;
            }
            if (!Program.Remote && uri == "about:blank")
            {
                return true;
            }
            // 只放行本机固定端口，避免 http://127.0.0.1:18080@evil.com 这类前缀绕过
            try
            {
                Uri parsed = new Uri(uri);
                Uri target;
                return Uri.TryCreate(Program.AppUrl, UriKind.Absolute, out target)
                        && parsed.Scheme == target.Scheme && parsed.IdnHost == target.IdnHost
                        && parsed.Port == target.Port
                        && string.IsNullOrEmpty(parsed.UserInfo);
            }
            catch (UriFormatException)
            {
                return false;
            }
        }

        private void StartBackend()
        {
            string baseDir = AppDomain.CurrentDomain.BaseDirectory;
            string backendExe = Path.Combine(baseDir, "FileHubBackend.exe");
            if (!File.Exists(backendExe))
            {
                backendExe = Path.Combine(baseDir, "FileHub.exe");
            }
            if (string.Equals(Path.GetFullPath(backendExe),
                    Path.GetFullPath(Application.ExecutablePath),
                    StringComparison.OrdinalIgnoreCase))
            {
                throw new InvalidOperationException(ShellUi.T(
                        "找不到后台程序 FileHubBackend.exe。",
                        "FileHubBackend.exe was not found."));
            }

            ProcessStartInfo info = new ProcessStartInfo(backendExe);
            info.WorkingDirectory = baseDir;
            info.UseShellExecute = false;
            info.CreateNoWindow = true;
            info.RedirectStandardInput = true;
            info.RedirectStandardOutput = true;
            info.RedirectStandardError = true;
            info.EnvironmentVariables["FILE_HUB_DESKTOP_SHELL"] = "1";

            backend = new Process();
            backend.StartInfo = info;
            backend.EnableRaisingEvents = true;
            backend.Exited += OnBackendExited;
            backend.OutputDataReceived += delegate { };
            backend.ErrorDataReceived += delegate { };
            backend.Start();
            backend.BeginOutputReadLine();
            backend.BeginErrorReadLine();
            ownBackend = true;
            Log("backend started, pid=" + backend.Id);
        }

        private void OnBackendExited(object sender, EventArgs e)
        {
            if (exiting || !webReady || IsDisposed)
            {
                return;
            }
            try
            {
                BeginInvoke(new Action(delegate
                {
                    if (!exiting)
                    {
                        ShowStartupError(ShellUi.T("后台服务意外退出。",
                                "The backend service exited unexpectedly."));
                    }
                }));
            }
            catch (Exception)
            {
                // 窗口已经开始销毁，忽略
            }
        }

        // 服务就绪返回 null；失败返回给用户看的错误说明。
        private async Task<string> WaitForServerAsync(TimeSpan timeout)
        {
            DateTime deadline = DateTime.UtcNow.Add(timeout);
            while (DateTime.UtcNow < deadline)
            {
                if (exiting)
                {
                    return ShellUi.T("窗口已关闭。", "The window has been closed.");
                }
                if (IsServerUp(Program.AppUrl))
                {
                    return null;
                }
                if (ownBackend && backend != null && backend.HasExited)
                {
                    int code = backend.ExitCode;
                    Log("backend exited during startup, code=" + code);
                    return ShellUi.T(
                            "后台服务启动失败（进程已退出，退出码 " + code + "），请查看应用日志。",
                            "The backend failed to start (process exited with code " + code + "). "
                                    + "Please check the application log.");
                }
                await Task.Delay(300);
            }
            return ShellUi.T("后台服务没有在 90 秒内就绪，请查看应用日志。",
                    "The backend was not ready within 90 seconds. Please check the application log.");
        }

        private static bool IsServerUp(string url)
        {
            try
            {
                HttpWebRequest request = (HttpWebRequest)WebRequest.Create(url + "/actuator/health");
                if (!Program.Remote) request.Proxy = null;
                request.AllowAutoRedirect = false;
                request.Timeout = Program.Remote ? 8000 : 1200;
                request.ReadWriteTimeout = request.Timeout;
                request.KeepAlive = false;
                using (HttpWebResponse response = (HttpWebResponse)request.GetResponse())
                {
                    return (int)response.StatusCode == 200;
                }
            }
            catch (Exception)
            {
                return false;
            }
        }

        private void OnFormClosing(object sender, FormClosingEventArgs e)
        {
            Log("form closing, reason=" + e.CloseReason + ", exiting=" + exiting);
            if (exiting)
            {
                return;
            }
            if (e.CloseReason == CloseReason.UserClosing)
            {
                e.Cancel = true;
                CloseChoice choice = ClosePrompt.Show(this);
                Log("close choice=" + choice);
                if (choice == CloseChoice.MinimizeToTray)
                {
                    MinimizeToTray();
                }
                else if (choice == CloseChoice.Exit)
                {
                    ExitApplication();
                }
                return;
            }

            // 注销/关机等系统关闭：不弹窗，直接清理
            exiting = true;
            StopBackend();
        }

        private void MinimizeToTray()
        {
            Hide();
            if (trayIcon != null)
            {
                // 气泡提示无法指定字体；这里靠语言回退，保证英文系统上不出现方块
                trayIcon.ShowBalloonTip(2500, "FileHub",
                        ShellUi.T("已最小化到系统托盘，双击图标可重新打开。",
                                "Minimized to the system tray. Double-click the icon to reopen."),
                        ToolTipIcon.Info);
            }
        }

        private void RestoreFromTray()
        {
            Opacity = 1;
            ShowInTaskbar = true;
            Show();
            if (WindowState == FormWindowState.Minimized)
            {
                WindowState = FormWindowState.Normal;
            }
            Activate();
            BringToFront();
        }

        private void OpenDataDir()
        {
            try
            {
                string dir = dataDir != null ? dataDir : GetDataDir();
                Directory.CreateDirectory(dir);
                Process.Start("explorer.exe", "\"" + dir + "\"");
            }
            catch (Exception ex)
            {
                MessageBox.Show(this,
                        ShellUi.T("无法打开数据目录：", "Could not open the data folder: ")
                                + ex.Message,
                        "FileHub", MessageBoxButtons.OK, MessageBoxIcon.Warning);
            }
        }

        private void ExitApplication()
        {
            if (exiting)
            {
                return;
            }
            exiting = true;
            if (trayIcon != null)
            {
                trayIcon.Visible = false;
                trayIcon.Dispose();
                trayIcon = null;
            }
            StopBackend();
            Close();
            Application.Exit();
        }

        private void StopBackend()
        {
            if (!ownBackend || backend == null)
            {
                return;
            }
            try
            {
                if (!backend.HasExited && backend.StandardInput != null)
                {
                    // Java 侧读到 EOF 会优雅关闭 Spring，再退出进程
                    backend.StandardInput.Close();
                    Log("backend stdin closed, waiting for graceful exit");
                }
                if (!backend.WaitForExit(12000))
                {
                    Log("backend did not exit in 12s, killing");
                    backend.Kill();
                    backend.WaitForExit(3000);
                }
                Log("backend exited, code=" + backend.ExitCode);
            }
            catch (Exception ex)
            {
                Log("stop backend failed: " + ex);
            }
        }

        private void OnFormClosed(object sender, FormClosedEventArgs e)
        {
            Log("form closed, reason=" + e.CloseReason + ", exiting=" + exiting);
            if (!exiting)
            {
                exiting = true;
                StopBackend();
            }
            if (trayIcon != null)
            {
                trayIcon.Visible = false;
                trayIcon.Dispose();
                trayIcon = null;
            }
            try
            {
                healthTimer.Dispose();
                webView.Dispose();
            }
            catch (Exception)
            {
                // 忽略销毁异常
            }
        }

        private void ShowStartupError(string detail)
        {
            if (exiting)
            {
                return;
            }
            RestoreFromTray();
            string logPath = Path.Combine(dataDir != null ? dataDir : GetDataDir(), "logs", "filehub.log");
            Log("startup error: " + detail);
            MessageBox.Show(this,
                    detail + ShellUi.T("\n\n应用日志：", "\n\nApplication log: ") + logPath
                            + ShellUi.T("\n外壳日志：", "\nShell log: ")
                            + Path.Combine(GetDataDir(), "logs", "shell.log"),
                    ShellUi.T("FileHub 启动失败", "FileHub failed to start"),
                    MessageBoxButtons.OK, MessageBoxIcon.Error);
            ExitApplication();
        }

        private static string GetDataDir()
        {
            string local = Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData);
            return Program.Remote ? Program.ClientDir : Path.Combine(local, "FileHubData");
        }

        private static void OpenExternal(string uri)
        {
            if (string.IsNullOrEmpty(uri))
            {
                return;
            }
            // 只把网页/邮件链接交给默认浏览器，不触发 file:、shell: 等协议处理器
            if (!uri.StartsWith("http://", StringComparison.OrdinalIgnoreCase)
                    && !uri.StartsWith("https://", StringComparison.OrdinalIgnoreCase)
                    && !uri.StartsWith("mailto:", StringComparison.OrdinalIgnoreCase))
            {
                Log("blocked external uri: " + uri);
                return;
            }
            try
            {
                Process.Start(uri);
            }
            catch (Exception)
            {
                // 没有可用的外部程序时忽略
            }
        }

        internal static void Log(string message)
        {
            try
            {
                string dir = Path.Combine(GetDataDir(), "logs");
                Directory.CreateDirectory(dir);
                File.AppendAllText(Path.Combine(dir, "shell.log"),
                        DateTime.Now.ToString("yyyy-MM-dd HH:mm:ss") + " " + message + Environment.NewLine);
            }
            catch (Exception)
            {
                // 日志失败不影响主流程
            }
        }
    }

    internal enum CloseChoice
    {
        Cancel,
        MinimizeToTray,
        Exit
    }

    internal sealed class ClosePrompt : Form
    {
        private CloseChoice choice = CloseChoice.Cancel;

        private ClosePrompt()
        {
            Text = ShellUi.T("关闭 FileHub", "Close FileHub");
            FormBorderStyle = FormBorderStyle.FixedDialog;
            StartPosition = FormStartPosition.CenterParent;
            MaximizeBox = false;
            MinimizeBox = false;
            ShowInTaskbar = false;
            // 不用固定像素布局：中英文按钮宽度差异很大，交给自动布局
            AutoSize = true;
            AutoSizeMode = AutoSizeMode.GrowAndShrink;
            Font = ShellUi.Font(9F);
            Padding = new Padding(20, 18, 20, 16);

            TableLayoutPanel layout = new TableLayoutPanel();
            layout.AutoSize = true;
            layout.AutoSizeMode = AutoSizeMode.GrowAndShrink;
            layout.ColumnCount = 1;
            layout.RowCount = 2;
            layout.Dock = DockStyle.Fill;
            Controls.Add(layout);

            Label label = new Label();
            label.Text = ShellUi.T(
                    "要最小化到系统托盘继续运行，还是直接退出 FileHub？",
                    "Minimize FileHub to the system tray, or exit now?");
            label.AutoSize = true;
            label.MaximumSize = new Size(460, 0);
            label.Margin = new Padding(0);
            layout.Controls.Add(label, 0, 0);

            FlowLayoutPanel buttons = new FlowLayoutPanel();
            buttons.AutoSize = true;
            buttons.AutoSizeMode = AutoSizeMode.GrowAndShrink;
            buttons.FlowDirection = FlowDirection.RightToLeft;
            buttons.WrapContents = false;
            buttons.Anchor = AnchorStyles.Right;
            buttons.Margin = new Padding(0, 14, 0, 0);
            layout.Controls.Add(buttons, 0, 1);

            Button trayButton = CreateButton(ShellUi.T("最小化到托盘", "Minimize to tray"));
            trayButton.Click += delegate
            {
                choice = CloseChoice.MinimizeToTray;
                Close();
            };
            buttons.Controls.Add(trayButton);

            Button exitButton = CreateButton(ShellUi.T("直接退出", "Exit"));
            exitButton.Click += delegate
            {
                choice = CloseChoice.Exit;
                Close();
            };
            buttons.Controls.Add(exitButton);

            Button cancelButton = CreateButton(ShellUi.T("取消", "Cancel"));
            cancelButton.Click += delegate
            {
                choice = CloseChoice.Cancel;
                Close();
            };
            buttons.Controls.Add(cancelButton);

            AcceptButton = trayButton;
            CancelButton = cancelButton;
        }

        private static Button CreateButton(string text)
        {
            Button button = new Button();
            button.Text = text;
            button.AutoSize = true;
            button.AutoSizeMode = AutoSizeMode.GrowAndShrink;
            button.MinimumSize = new Size(88, 32);
            button.Margin = new Padding(6, 0, 0, 0);
            return button;
        }

        internal static CloseChoice Show(Form owner)
        {
            using (ClosePrompt prompt = new ClosePrompt())
            {
                prompt.ShowDialog(owner);
                return prompt.choice;
            }
        }
    }

    /// <summary>
    /// 外壳文案与字体。ContextMenuStrip / MessageBox / 托盘气泡用的是系统默认字体，
    /// 在缺少中文字体的 Windows 上会把中文画成方块；这里显式挑一个已安装的中文字体，
    /// 找不到就把整个外壳切到英文（气泡和 MessageBox 无法单独指定字体）。
    /// 调试时可用 FILE_HUB_SHELL_LANG=zh|en 强制语言。
    /// </summary>
    internal static class ShellUi
    {
        private static readonly string[] CjkFamilies = new string[]
        {
            "Microsoft YaHei UI", "Microsoft YaHei",
            "Microsoft JhengHei UI", "Microsoft JhengHei",
            "SimSun", "NSimSun", "SimHei", "Noto Sans CJK SC"
        };

        private static bool cjkChecked;
        private static string cjkFamily;
        private static bool langChecked;
        private static bool useChinese;

        internal static string AvailableCjkFamily()
        {
            if (cjkChecked)
            {
                return cjkFamily;
            }
            cjkChecked = true;
            try
            {
                using (InstalledFontCollection fonts = new InstalledFontCollection())
                {
                    FontFamily[] families = fonts.Families;
                    for (int i = 0; i < CjkFamilies.Length && cjkFamily == null; i++)
                    {
                        for (int j = 0; j < families.Length; j++)
                        {
                            if (string.Equals(families[j].Name, CjkFamilies[i],
                                    StringComparison.OrdinalIgnoreCase))
                            {
                                cjkFamily = families[j].Name;
                                break;
                            }
                        }
                    }
                }
            }
            catch (Exception)
            {
                // 字体枚举失败就当作没有中文字体，走英文回退
            }
            return cjkFamily;
        }

        internal static bool HasCjkFont()
        {
            return AvailableCjkFamily() != null;
        }

        internal static bool UseChinese
        {
            get
            {
                if (langChecked)
                {
                    return useChinese;
                }
                langChecked = true;
                string forced = Environment.GetEnvironmentVariable("FILE_HUB_SHELL_LANG");
                if (!string.IsNullOrEmpty(forced))
                {
                    string lang = forced.Trim().ToLowerInvariant();
                    if (lang == "zh" || lang.StartsWith("zh-"))
                    {
                        useChinese = true;
                        return useChinese;
                    }
                    if (lang == "en" || lang.StartsWith("en-"))
                    {
                        useChinese = false;
                        return useChinese;
                    }
                }
                useChinese = HasCjkFont();
                return useChinese;
            }
        }

        internal static Font Font(float size)
        {
            string family = UseChinese ? AvailableCjkFamily() : null;
            if (family != null)
            {
                try
                {
                    return new Font(family, size);
                }
                catch (ArgumentException)
                {
                    // 字体名在这台机器上不可用，退回系统 UI 字体
                }
            }
            Font baseFont = SystemFonts.MessageBoxFont;
            if (baseFont != null)
            {
                return new Font(baseFont.FontFamily, size, baseFont.Style);
            }
            return new Font(FontFamily.GenericSansSerif, size);
        }

        internal static string T(string chinese, string english)
        {
            return UseChinese ? chinese : english;
        }
    }
}
