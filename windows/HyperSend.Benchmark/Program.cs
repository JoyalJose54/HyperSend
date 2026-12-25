using System.Diagnostics;
using System.Globalization;
using HyperSend.Core;
using HyperSend.Core.Session;

// Command-line HyperSend. Uses the same engine and protocol as the desktop and phone apps.
Console.OutputEncoding = System.Text.Encoding.UTF8;
CultureInfo.CurrentCulture = CultureInfo.InvariantCulture;
if (args.Length == 0) return Usage();
using var cts = new CancellationTokenSource();
Console.CancelKeyPress += (_, e) => { e.Cancel = true; cts.Cancel(); };
string me = Environment.MachineName;
string Opt(string name, string fallback) { int i = Array.IndexOf(args, name); return i >= 0 && i + 1 < args.Length ? args[i + 1] : fallback; }

try
{
    switch (args[0].ToLowerInvariant())
    {
        case "discover": return await Discover();
        case "receive": case "server": return Receive();
        case "send": return await Send();
        case "speedtest": case "client": return await Speed();
        case "loopback": return await Loopback();
        default: return Usage();
    }
}
catch (Exception e) when (e is TransferException or OperationCanceledException or IOException)
{
    Console.WriteLine(); Console.Error.WriteLine($"Failed: {e.Message}"); return 1;
}

int Usage()
{
    Console.WriteLine("""
        hypersend discover                                Show the Wi-Fi link and nearby devices
        hypersend receive   [--dir <folder>] [--yes]      Wait for files (--yes accepts without asking)
        hypersend send      <files or folders...> [--ip <address>] [--streams 6]
        hypersend speedtest [--ip <address>] [--seconds 4] [--counts 2,4,6,8,12]
                                                          Find the fastest stream count (nothing is saved)
        hypersend loopback  [--mb 2048]                   Check this PC alone, disk to disk
        """);
    return 0;
}

async Task<int> Discover()
{
    Console.WriteLine(NetworkDiscovery.QueryLinkHealth());
    using var d = new Discovery(Guid.NewGuid().ToString("N"), me, "pc", 0, Proto.UdpPort);
    var peers = await d.ScanAsync(1500, cts.Token);
    if (peers.Count == 0) Console.WriteLine("No devices found. Open HyperSend on the phone.");
    foreach (var p in peers) Console.WriteLine($"{p.Name}  {p.Host}:{p.Port}  over {p.Link}");
    return 0;
}

async Task<(string host, int port)> Target()
{
    int port = int.Parse(Opt("--port", Proto.TcpPort.ToString())); string ip = Opt("--ip", "auto");
    if (ip != "auto") return (ip, port);
    using var d = new Discovery(Guid.NewGuid().ToString("N"), me, "pc", 0, 0);
    for (int i = 0; i < 4; i++)
    {
        var p = await d.ScanAsync(1000, cts.Token);
        if (p.Count > 0) { var best = p.OrderByDescending(x => x.Rank).First(); Console.WriteLine($"Found {best.Name} at {best.Host} over {best.Link}"); return (best.Host, best.Port); }
    }
    throw new TransferException("No device found. Open HyperSend on the phone, or pass --ip.");
}

int Receive()
{
    string dir = Opt("--dir", Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.UserProfile), "Downloads", "HyperSend"));
    var ui = new ConsoleEvents(args.Contains("--yes")); int port = int.Parse(Opt("--port", Proto.TcpPort.ToString()));
    using var srv = new ReceiverServer(() => dir, ui, port); using var d = new Discovery(Guid.NewGuid().ToString("N"), me, "pc", srv.Port);
    Console.WriteLine($"Visible as {me}. Saving to {dir}. Press Ctrl+C to stop."); Console.Out.Flush();
    int left = int.Parse(Opt("--count", "0"));
    while (!cts.IsCancellationRequested && (left == 0 || ui.Ended < left)) cts.Token.WaitHandle.WaitOne(100);
    Thread.Sleep(300);
    return 0;
}

async Task<int> Send()
{
    var paths = new List<string>();
    for (int i = 1; i < args.Length; i++) if (args[i].StartsWith("--")) i++; else paths.Add(args[i]);
    using var src = new DiskSource(paths); var (host, port) = await Target();
    var tx = new TransferSender(host, me, port) { OnCode = c => Console.WriteLine($"CODE {c}  (check that the other device shows the same)"), OnProgress = ConsoleEvents.Show };
    var r = await tx.SendAsync(src, int.Parse(Opt("--streams", Proto.DefaultStreams.ToString())), cts.Token);
    Console.WriteLine($"\nOK {r.Bytes} bytes, {src.Files.Count} files, {r.Seconds:F2} s, {r.MBps:F1} MB/s"); return 0;
}

async Task<int> Speed()
{
    var (host, port) = await Target(); double secs = double.Parse(Opt("--seconds", "4"));
    var tx = new TransferSender(host, me, port) { OnCode = c => Console.WriteLine($"Accept the speed test on the other device. CODE {c}"), OnProgress = ConsoleEvents.Show };
    var r = await tx.SpeedTestAsync(Opt("--counts", "2,4,6,8,12").Split(',').Select(int.Parse).ToArray(), secs, cts.Token); Console.WriteLine();
    foreach (var p in r) Console.WriteLine($"{p.Streams,3} streams  {p.MBps,7:F1} MB/s");
    Console.WriteLine($"Best setting: {TransferSender.Best(r)} streams"); return 0;
}

async Task<int> Loopback()
{
    string dir = Path.Combine(Path.GetTempPath(), "hypersend_loopback_" + Guid.NewGuid().ToString("N")); Directory.CreateDirectory(dir);
    try
    {
        long mb = long.Parse(Opt("--mb", "2048")); var f = Path.Combine(dir, "test.bin"); var b = new byte[1 << 20]; Random.Shared.NextBytes(b);
        await using (var fs = File.Create(f)) for (long i = 0; i < mb; i++) fs.Write(b);
        var ui = new ConsoleEvents(true); using var srv = new ReceiverServer(() => Path.Combine(dir, "out"), ui, 0); using var src = new DiskSource(new[] { f });
        var r = await new TransferSender("127.0.0.1", me, srv.Port).SendAsync(src, 6, cts.Token);
        Console.WriteLine($"\nLoopback, disk to disk, encrypted: {r.MBps:F0} MB/s"); return 0;
    }
    finally { try { Directory.Delete(dir, true); } catch { } }
}

sealed class ConsoleEvents : IReceiverEvents
{
    private readonly bool _yes; public volatile int Ended; public ConsoleEvents(bool yes) { _yes = yes; }
    public Task<bool> OnOfferAsync(IncomingOffer o, CancellationToken ct)
    {
        Console.WriteLine($"{o.DeviceName} wants to {(o.IsSpeedTest ? "run a speed test" : $"send {o.Files.Count} file(s), {o.TotalBytes / 1e6:F1} MB")}\nCODE {o.Code}");
        if (_yes) return Task.FromResult(true);
        Console.Write("Same code on the other device? Accept [y/N]: ");
        return Task.Run(() => Console.ReadLine()?.Trim().StartsWith("y", StringComparison.OrdinalIgnoreCase) == true, CancellationToken.None);
    }
    public static void Show(Progress2 p)
    {
        if (Console.IsOutputRedirected) return;
        Console.Write($"\r{(p.Total > 0 ? $"{100.0 * p.Done / p.Total,5:F1}%  " : "")}{p.CurrentMBps,6:F1} MB/s now  {p.AverageMBps,6:F1} MB/s average   ");
    }
    public void OnProgress(Progress2 p) => Show(p);
    public void OnFinished(IncomingOffer o, TransferResult r) { Console.WriteLine($"\nOK {r.Bytes} bytes, {r.SavedPaths.Count} files, {r.Seconds:F2} s, {r.MBps:F1} MB/s"); Ended++; }
    public void OnFailed(string m) { Console.WriteLine($"\nFAIL {m}"); Ended++; }
}
