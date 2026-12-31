using System;
using System.IO;
using System.Linq;
using System.Diagnostics;
using System.Threading.Tasks;
using System.Security.Cryptography;
using System.Windows.Forms;
using System.Drawing;
using System.Net;
using System.IO.Compression;

class IslesVideo : Form {
    const string Binary = "ffmpeg-win-x86_64-v7.1.exe";
    const string Sha = "2CE797A0F88D7F067180338FB227F7B1928EA727BD9A4D7A1D022F7C52AF71A3";
    const string Package = "https://files.pythonhosted.org/packages/2c/c6/fa760e12a2483469e2bf5058c5faff664acf66cadb4df2ad6205b016a73d/imageio_ffmpeg-0.6.0-py3-none-win_amd64.whl";
    readonly ComboBox size = new ComboBox { DropDownStyle = ComboBoxStyle.DropDownList };
    readonly Button select = new Button { Text = "选择视频并生成副本…" };
    readonly Label status = new Label { AutoEllipsis = true };
    bool busy, closeWhenIdle;
    static volatile bool cancelled;

    void Cancel() {
        cancelled = true;
        status.Text = "正在取消，请稍候…";
        select.Enabled = false;
    }
    static void CheckCancelled() {
        if (cancelled) throw new OperationCanceledException("已取消。已完成的副本仍然保留。");
    }
    IslesVideo() {
        Text = "双屿文件 · 弱网视频助手";
        Font = new Font("Microsoft YaHei UI", 10);
        ClientSize = new Size(520,260);
        StartPosition = FormStartPosition.CenterScreen;
        FormBorderStyle = FormBorderStyle.FixedDialog;
        MaximizeBox = false;
        var title = new Label { Text = "为手机生成低码率视频", Font = new Font(Font.FontFamily, 15, FontStyle.Bold) };
        title.SetBounds(22,18,480,38);
        var note = new Label { Text = "选择共享文件夹里的原视频，可多选。副本会保存在原文件旁边，原件不变。完成后在手机上刷新目录，播放原视频并切换画质。" };
        note.SetBounds(24,64,475,62);
        size.Items.AddRange(new object[]{"360p · 低流量","480p · 标清","720p · 高清"});
        size.SelectedIndex = 1;
        size.SetBounds(24,138,175,35);
        select.SetBounds(214,132,280,42);
        status.SetBounds(24,190,470,60);
        status.Text = "请确保有写入权限和足够的剩余空间。";
        Controls.AddRange(new Control[]{title,note,size,select,status});
        FormClosing += (s,e) => { if (busy) { e.Cancel=true; closeWhenIdle=true; Cancel(); } };
        select.Click += async (s,e) => {
            if (busy) { Cancel(); return; }
            using(var pick = new OpenFileDialog { Multiselect = true, Filter = "视频|*.mp4;*.mov;*.mkv;*.avi;*.webm;*.3gp;*.m4v;*.ts;*.flv;*.mpg;*.mpeg" }) {
                if (pick.ShowDialog() != DialogResult.OK) return;
                cancelled=false; busy=true; size.Enabled = false; select.Text = "取消处理";
                try {
                    int h = new int[]{360,480,720}[size.SelectedIndex];
                    string ffmpeg = Find();
                    if (ffmpeg == null) {
                        if (MessageBox.Show("首次使用需从 PyPI 获取并校验 FFmpeg，是否继续？", Text, MessageBoxButtons.YesNo) != DialogResult.Yes) return;
                        status.Text = "正在获取 FFmpeg…";
                        ffmpeg = await Task.Run(() => Install());
                    }
                    int i=0, written=0;
                    foreach (string file in pick.FileNames) {
                        CheckCancelled();
                        status.Text = (++i) + " / " + pick.FileNames.Length + "  正在处理 " + Path.GetFileName(file);
                        if (await Task.Run(() => Encode(ffmpeg,file,h))) written++;
                    }
                    status.Text = "已生成 " + written + " 个副本。已有同名副本或压缩后没有变小的项目已跳过。";
                } catch(Exception ex) { status.Text = ex.Message; }
                finally { busy=false; select.Enabled = size.Enabled = true; select.Text="选择视频并生成副本…"; if (closeWhenIdle) Close(); }
            }
        };
    }
    static string Local() { return Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),"IslesVideo",Binary); }
    static bool Valid(string file) {
        if (!File.Exists(file)) return false;
        using(var algo = SHA256.Create()) using(var stream = File.OpenRead(file))
            return BitConverter.ToString(algo.ComputeHash(stream)).Replace("-","") == Sha;
    }
    static string Find() {
        var dir = AppDomain.CurrentDomain.BaseDirectory;
        return new string[] { Path.Combine(dir,@"..\.tools\imageio_ffmpeg\binaries",Binary), Local() }.FirstOrDefault(Valid);
    }
    static string Install() {
        var dst = Local();
        Directory.CreateDirectory(Path.GetDirectoryName(dst));
        var package = Path.GetTempFileName();
        var staged = dst + Guid.NewGuid().ToString("N");
        try {
            ServicePointManager.SecurityProtocol = SecurityProtocolType.Tls12;
            using (var client = new WebClient()) {
                var timer = Stopwatch.StartNew();
                var download = client.DownloadFileTaskAsync(new Uri(Package),package);
                while (!download.IsCompleted) {
                    if (cancelled || timer.Elapsed >= TimeSpan.FromMinutes(10)) {
                        client.CancelAsync();
                        CheckCancelled();
                        throw new TimeoutException("下载超时，请重试。");
                    }
                    System.Threading.Thread.Sleep(250);
                }
                download.GetAwaiter().GetResult();
            }
            CheckCancelled();
            using (var zip = ZipFile.OpenRead(package))
                zip.GetEntry("imageio_ffmpeg/binaries/"+Binary).ExtractToFile(staged);
            if (!Valid(staged)) throw new IOException("FFmpeg 校验失败");
            File.Move(staged,dst);
            return dst;
        } finally { File.Delete(package); File.Delete(staged); }
    }
    static bool Encode(string ffmpeg,string file,int h) {
        if (ffmpeg == null || !File.Exists(file) || (h!=360 && h!=480 && h!=720)) throw new IOException("请检查原文件、分辨率和 FFmpeg");
        file = Path.GetFullPath(file);
        string dst = file+".isles-"+h+"p.mp4";
        if (File.Exists(dst)) return false;
        string tmp = Path.Combine(Path.GetDirectoryName(file),".isles-"+Guid.NewGuid().ToString("N")+".part");
        int rate = h==360 ? 450 : h==480 ? 800 : 1700;
        string scale = "scale=w='if(gte(iw,ih),-2,trunc(min(iw,"+h+")/2)*2)':h='if(gte(iw,ih),trunc(min(ih,"+h+")/2)*2,-2)'";
        var args = "-nostdin -v error -n -protocol_whitelist file -i \"" + file + "\" -map 0:V:0 -map 0:a:0? -map_metadata -1 -vf \"" + scale +
            "\" -c:v libx264 -preset veryfast -pix_fmt yuv420p -crf 25 -maxrate "+rate+"k -bufsize "+(rate*2)+
            "k -g 60 -c:a aac -ac 2 -b:a 96k -movflags +faststart -f mp4 \"" + tmp + "\"";
        try {
            using (var process = Process.Start(new ProcessStartInfo(ffmpeg,args){ UseShellExecute=false, CreateNoWindow=true })) {
                var timer = Stopwatch.StartNew();
                while (!process.WaitForExit(250)) {
                    if (!cancelled && timer.Elapsed < TimeSpan.FromHours(6)) continue;
                    try { process.Kill(); } catch (InvalidOperationException) { }
                    if (!process.WaitForExit(5000)) throw new IOException("未能停止本次编码，请检查磁盘。");
                    CheckCancelled();
                    throw new TimeoutException("单个视频处理超过 6 小时，已取消。");
                }
                CheckCancelled();
                if (process.ExitCode != 0 || !File.Exists(tmp)) throw new IOException("转换失败，请检查视频格式和目录写入权限。");
            }
            if (new FileInfo(tmp).Length >= new FileInfo(file).Length) return false;
            CheckCancelled();
            File.Move(tmp,dst);
            return true;
        } finally { if (File.Exists(tmp)) File.Delete(tmp); }
    }
    [STAThread] static int Main(string[] args) {
        if (args.Length == 2 && args[0] == "--480") {
            try { return Encode(Find(),args[1],480) ? 0 : 2; } catch(Exception){return 1;}
        }
        Application.EnableVisualStyles();
        Application.Run(new IslesVideo());
        return 0;
    }
}
