using System.Collections.ObjectModel;
using System.ComponentModel;
using System.Diagnostics;
using System.IO;
using System.Text.Json;
using System.Windows;
using System.Windows.Controls;
using HyperSend.Core;
using HyperSend.Core.Session;
using Microsoft.Win32;

namespace HyperSend.UI;

public sealed record FileRow(string Path, string Name, string Size);
public sealed record PeerRow(Peer Peer) { public string Name => Peer.Name; public string Detail => $"{Peer.Host} over {Peer.Link}"; }

public sealed class Settings
{
    public string Id { get; set; } = Guid.NewGuid().ToString("N");
    public string SaveDir { get; set; } = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.UserProfile), "Downloads", "HyperSend");
    /// <summary>Set by the speed test.</summary>
    public int Streams { get; set; } = Proto.DefaultStreams;
    private static string File_ => Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "HyperSend", "settings.json");
    public static Settings Load() { try { return JsonSerializer.Deserialize<Settings>(File.ReadAllText(File_)) ?? new(); } catch { return new(); } }
    public void Save() { try { Directory.CreateDirectory(Path.GetDirectoryName(File_)!); File.WriteAllText(File_, JsonSerializer.Serialize(this)); } catch { } }
}

public partial class MainWindow : Window, IReceiverEvents
{
    private readonly Settings _set = Settings.Load(); private readonly ObservableCollection<FileRow> _files = new();
    private readonly CancellationTokenSource _life = new(); private ReceiverServer? _server; private Discovery? _discovery;
    private CancellationTokenSource? _sending; private TaskCompletionSource<bool>? _answer; private bool _busy, _receiving;

    public MainWindow()
    {
        InitializeComponent(); _set.Save(); FileList.ItemsSource = _files; ShowSaveDir();
        try { _server = new ReceiverServer(() => _set.SaveDir, this); }
        catch (Exception) { TxtVisible.Text = "Cannot receive: port 5000 is in use"; }
        _discovery = new Discovery(_set.Id, Environment.MachineName, "pc", _server?.Port ?? 0);
        if (_server != null) TxtVisible.Text = _discovery.Visible ? $"Visible as {Environment.MachineName}" : "Not visible: port 5001 is in use";
        Loaded += (_, _) => { _ = Watch(); };
    }

    private async Task Watch()
    {
        while (!_life.IsCancellationRequested)
        {
            try
            {
                if (!_busy)
                {
                    var link = await Task.Run(NetworkDiscovery.QueryLinkHealth); var peers = await _discovery!.ScanAsync(1200, _life.Token);
                    TxtLink.Text = Describe(link);
                    var rows = peers.Select(p => new PeerRow(p)).ToList();
                    if (PeerList.ItemsSource is not List<PeerRow> old || !old.SequenceEqual(rows)) PeerList.ItemsSource = rows;
                    TxtSearching.Visibility = rows.Count == 0 ? Visibility.Visible : Visibility.Collapsed;
                }
                await Task.Delay(1500, _life.Token);
            }
            catch (OperationCanceledException) { return; }
            catch (Exception e) { Debug.WriteLine(e); await Task.Delay(1500); }
        }
    }

    private static string Describe(LinkHealthInfo l)
    {
        if (l.Ssid == "Unknown") return "Wi-Fi is not connected";
        string s = $"{l.Ssid}, {l.Band}, {l.TransmitRateMbps:F0} Mbps";
        if (l.Band.StartsWith("2.4")) return s + ". This is slow: set the phone hotspot to 5 GHz.";
        // On battery, Windows puts Wi-Fi in power saving, which halved PC to phone speed when measured.
        return SystemParameters.PowerLineStatus == PowerLineStatus.Offline ? s + ". On battery: plug in the charger for full sending speed." : s;
    }

    // Choosing files
    private void Add(IEnumerable<string> paths)
    {
        foreach (var p in paths.Where(p => _files.All(f => f.Path != p)))
            if (Directory.Exists(p)) _files.Add(new FileRow(p, System.IO.Path.GetFileName(p.TrimEnd('\\')) is { Length: > 0 } n ? n : p, "Folder"));
            else if (File.Exists(p)) _files.Add(new FileRow(p, System.IO.Path.GetFileName(p), Size(new FileInfo(p).Length)));
        ShowFiles();
    }
    private void ShowFiles()
    {
        TxtDropHint.Visibility = _files.Count == 0 ? Visibility.Visible : Visibility.Collapsed; BtnClear.Visibility = _files.Count > 0 ? Visibility.Visible : Visibility.Collapsed;
        TxtFiles.Text = _files.Count == 0 ? "Files to send" : $"Files to send ({_files.Count})";
    }
    private void BtnFiles_Click(object s, RoutedEventArgs e) { var d = new OpenFileDialog { Multiselect = true }; if (d.ShowDialog(this) == true) Add(d.FileNames); }
    private void BtnFolder_Click(object s, RoutedEventArgs e) { var d = new OpenFolderDialog { Multiselect = true }; if (d.ShowDialog(this) == true) Add(d.FolderNames); }
    private void BtnClear_Click(object s, RoutedEventArgs e) { _files.Clear(); ShowFiles(); }
    private void Window_DragOver(object s, DragEventArgs e) { e.Effects = !_busy && e.Data.GetDataPresent(DataFormats.FileDrop) ? DragDropEffects.Copy : DragDropEffects.None; e.Handled = true; }
    private void Window_Drop(object s, DragEventArgs e) { if (!_busy && e.Data.GetData(DataFormats.FileDrop) is string[] p) Add(p); }
    private void BtnSaveDir_Click(object s, RoutedEventArgs e) { var d = new OpenFolderDialog(); if (d.ShowDialog(this) == true) { _set.SaveDir = d.FolderName; _set.Save(); ShowSaveDir(); } }
    private void ShowSaveDir() => TxtSaveDir.Text = "Saving to " + _set.SaveDir;

    // Sending
    private async void BtnSend_Click(object s, RoutedEventArgs e)
    {
        if (_busy || ((FrameworkElement)s).DataContext is not PeerRow row) return;
        if (_files.Count == 0) { BtnFiles_Click(s, e); if (_files.Count == 0) return; }
        var paths = _files.Select(f => f.Path).ToArray();
        await Run(row.Peer, async (tx, ct) =>
        {
            using var src = await Task.Run(() => new DiskSource(paths), ct);
            Work("Waiting for " + row.Name, $"{Count(src.Files.Count)}, {Size(src.Files.Sum(f => f.Size))}. Accept it on the other device.", code: "······");
            var r = await tx.SendAsync(src, _set.Streams, ct);
            _files.Clear(); ShowFiles(); Finish("Sent to " + row.Name, $"{Count(src.Files.Count)}, {Size(r.Bytes)} in {r.Seconds:F1} s", r.MBps);
        });
    }

    private async void BtnSpeed_Click(object s, RoutedEventArgs e)
    {
        if (_busy || ((FrameworkElement)s).DataContext is not PeerRow row) return;
        await Run(row.Peer, async (tx, ct) =>
        {
            Work("Speed test with " + row.Name, "Accept it on the other device. It takes about 50 seconds and saves nothing.", code: "······");
            var r = await tx.SpeedTestAsync(new[] { 2, 4, 6, 8, 12 }, 4, ct); _set.Streams = TransferSender.Best(r); _set.Save();
            Finish("Speed test finished", string.Join("\n", r.Select(p => $"{p.Streams} streams: {p.MBps:F0} MB/s")) + $"\nHyperSend will use {_set.Streams} streams when sending from this PC.", r.Max(p => p.MBps));
        });
    }

    private async Task Run(Peer peer, Func<TransferSender, CancellationToken, Task> job)
    {
        _busy = true; _receiving = false; _sending = new CancellationTokenSource(); var ct = _sending.Token;
        var tx = new TransferSender(peer.Host, Environment.MachineName, peer.Port) { OnCode = c => Ui(() => WorkCode.Text = c), OnProgress = OnProgress };
        try { await job(tx, ct); }
        catch (OperationCanceledException) { Home(); }
        catch (Exception ex) { Problem(ex.Message); }
        finally { _sending = null; }
    }

    // Receiving
    public async Task<bool> OnOfferAsync(IncomingOffer o, CancellationToken ct)
    {
        var answer = new TaskCompletionSource<bool>(TaskCreationOptions.RunContinuationsAsynchronously);
        bool free = await Dispatcher.InvokeAsync(() =>
        {
            if (_busy) return false;
            _busy = _receiving = true; _answer = answer;
            string what = o.IsSpeedTest ? "Nothing is saved during a speed test." : $"{(o.Files.Count == 1 ? o.Files[0].Path : Count(o.Files.Count))}, {Size(o.TotalBytes)}";
            Work(o.IsSpeedTest ? $"{o.DeviceName} wants to run a speed test" : $"{o.DeviceName} wants to send you files", what, o.Code, accept: true);
            if (WindowState == WindowState.Minimized) WindowState = WindowState.Normal; Activate(); return true;
        });
        if (!free) return false;
        using var reg = ct.Register(() => answer.TrySetResult(false));
        return await answer.Task;
    }
    private void BtnAccept_Click(object s, RoutedEventArgs e) { BtnAccept.Visibility = Visibility.Collapsed; BtnStop.Content = "Cancel"; WorkTitle.Text = "Receiving"; _answer?.TrySetResult(true); }

    private long _shown;
    public void OnProgress(Progress2 p)
    {
        long now = Environment.TickCount64; if (now - Interlocked.Read(ref _shown) < 150) return; Interlocked.Exchange(ref _shown, now);
        Ui(() =>
        {
            if (!_busy) return;
            CodeBox.Visibility = BtnAccept.Visibility = Visibility.Collapsed; SpeedBox.Visibility = Visibility.Visible;
            WorkSpeed.Text = $"{p.CurrentMBps:F0} MB/s"; WorkBar.IsIndeterminate = p.Total == 0; if (p.Total > 0) WorkBar.Value = (double)p.Done / p.Total;
            double left = p.AverageMBps > 0.1 ? (p.Total - p.Done) / 1e6 / p.AverageMBps : 0;
            WorkStats.Text = p.Total == 0 ? $"Average {p.AverageMBps:F0} MB/s" : $"{Size(p.Done)} of {Size(p.Total)}, average {p.AverageMBps:F0} MB/s, {(left < 90 ? $"{left:F0} s" : $"{left / 60:F0} min")} left";
        });
    }
    public void OnFinished(IncomingOffer o, TransferResult r) => Ui(() =>
    {
        if (o.IsSpeedTest) Finish("Speed test finished", "Details are on the other device.", r.MBps);
        else { Finish("Received from " + o.DeviceName, $"{Count(r.SavedPaths.Count)}, {Size(r.Bytes)} in {r.Seconds:F1} s", r.MBps); BtnOpen.Visibility = Visibility.Visible; }
    });
    public void OnFailed(string m) => Ui(() => { if (_receiving) Problem(m); });

    // One panel, four states
    private void Work(string title, string detail, string? code, bool accept = false)
    {
        HomePanel.Visibility = Visibility.Collapsed; WorkPanel.Visibility = Visibility.Visible; WorkTitle.Text = title; WorkDetail.Text = detail;
        CodeBox.Visibility = code == null ? Visibility.Collapsed : Visibility.Visible; WorkCode.Text = code ?? ""; SpeedBox.Visibility = BtnOpen.Visibility = Visibility.Collapsed;
        BtnAccept.Visibility = accept ? Visibility.Visible : Visibility.Collapsed; BtnStop.Content = accept ? "Decline" : "Cancel"; _done = false;
    }
    private bool _done;
    private void Finish(string title, string detail, double mbps)
    {
        Work(title, detail, null); SpeedBox.Visibility = Visibility.Visible; WorkBar.IsIndeterminate = false; WorkBar.Value = 1; WorkSpeed.Text = $"{mbps:F0} MB/s"; WorkStats.Text = "Average speed";
        BtnStop.Content = "Done"; _done = true; _busy = false;
    }
    private void Problem(string m) { Work("Transfer stopped", m, null); BtnStop.Content = "Close"; _done = true; _busy = false; }
    private void Home() { WorkPanel.Visibility = Visibility.Collapsed; HomePanel.Visibility = Visibility.Visible; _busy = _receiving = false; }
    private void BtnStop_Click(object s, RoutedEventArgs e)
    {
        if (_done) { Home(); return; }
        if (_answer is { Task.IsCompleted: false }) { _answer.TrySetResult(false); Home(); return; }
        if (_receiving) _server?.CancelCurrent(); else _sending?.Cancel();
    }
    private void BtnOpen_Click(object s, RoutedEventArgs e) { Directory.CreateDirectory(_set.SaveDir); Process.Start(new ProcessStartInfo(_set.SaveDir) { UseShellExecute = true }); }

    private void Window_Closing(object? s, CancelEventArgs e)
    {
        if (_busy && MessageBox.Show(this, "A transfer is running. Stop it and close?", "HyperSend", MessageBoxButton.YesNo) != MessageBoxResult.Yes) { e.Cancel = true; return; }
        _life.Cancel(); _sending?.Cancel(); _answer?.TrySetResult(false); _server?.Dispose(); _discovery?.Dispose();
    }

    private void Ui(Action a) => Dispatcher.BeginInvoke(a);
    private static string Count(int n) => n == 1 ? "1 file" : $"{n} files";
    private static string Size(long b) => b < 1000 ? $"{b} B" : b < 1_000_000 ? $"{b / 1e3:F0} KB" : b < 1_000_000_000 ? $"{b / 1e6:F1} MB" : $"{b / 1e9:F2} GB";
}
