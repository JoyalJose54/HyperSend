using System.Buffers.Binary;
using System.Collections.Concurrent;
using System.Diagnostics;
using System.Net;
using System.Net.Sockets;
using System.Security.Cryptography;

namespace HyperSend.Core.Session;

public sealed record IncomingOffer(string DeviceName, string Code, bool IsSpeedTest, IReadOnlyList<ManifestEntry> Files, long TotalBytes);
public sealed record Progress2(long Done, long Total, double CurrentMBps, double AverageMBps, double Seconds);
public sealed record TransferResult(long Bytes, double Seconds, IReadOnlyList<string> SavedPaths)
{
    /// <summary>Decimal megabytes per second, the unit used by link speeds.</summary>
    public double MBps => Seconds > 0 ? Bytes / 1e6 / Seconds : 0;
}

/// <summary>Speed over a sliding two-second window plus the overall average.</summary>
public sealed class RateMeter
{
    private readonly Stopwatch _sw = new(); private readonly Queue<(double t, long b)> _w = new(); private readonly object _l = new();
    public void Start() { lock (_l) if (!_sw.IsRunning) _sw.Start(); }
    public double Seconds => _sw.Elapsed.TotalSeconds;
    public Progress2 Sample(long moved, long done, long total)
    {
        lock (_l)
        {
            double t = Seconds; _w.Enqueue((t, moved));
            while (_w.Count > 2 && t - _w.Peek().t > 2) _w.Dequeue();
            var (t0, b0) = _w.Peek();
            return new Progress2(done, total, t - t0 > 0.05 ? (moved - b0) / 1e6 / (t - t0) : 0, t > 0.05 ? moved / 1e6 / t : 0, t);
        }
    }
}

public interface IReceiverEvents
{
    /// <summary>Ask the user. The token is cancelled if the sender gives up.</summary>
    Task<bool> OnOfferAsync(IncomingOffer offer, CancellationToken ct);
    void OnProgress(Progress2 p);
    void OnFinished(IncomingOffer offer, TransferResult result);
    void OnFailed(string message);
}

/// <summary>Listens for the whole life of the app and handles one transfer at a time.</summary>
public sealed class ReceiverServer : IDisposable
{
    private readonly Func<string> _dest; private readonly IReceiverEvents _ev; private readonly Socket _listener;
    private readonly CancellationTokenSource _cts = new(); private readonly object _l = new(); private Active? _active;
    public int Port { get; }

    private sealed class Active : IDisposable
    {
        public required SecureChannel Ctl; public required IncomingOffer Offer; public required Layout Layout;
        public IncomingStore? Store; public long SessionId; public int MaxStreams; public bool Accepted;
        public readonly HashSet<int> Ids = new(); public readonly HashSet<Socket> Streams = new();
        public readonly ConcurrentQueue<int> Acks = new(); public readonly RateMeter Meter = new();
        public long Moved; public long Resumed; public readonly CancellationTokenSource Stop = new();
        public readonly TaskCompletionSource Done = new(TaskCreationOptions.RunContinuationsAsynchronously);
        public void Fail(Exception e) => Done.TrySetException(e);
        public void Dispose()
        {
            Stop.Cancel(); Ctl.Dispose();
            lock (Streams) foreach (var s in Streams) s.Dispose();
        }
    }

    public ReceiverServer(Func<string> destination, IReceiverEvents events, int port = Proto.TcpPort)
    {
        _dest = destination; _ev = events;
        _listener = new Socket(AddressFamily.InterNetwork, SocketType.Stream, ProtocolType.Tcp) { ExclusiveAddressUse = true };
        // Must be set before Listen: the TCP window scale is fixed during the handshake.
        _listener.ReceiveBufferSize = Proto.SocketBuffer;
        _listener.Bind(new IPEndPoint(IPAddress.Any, port)); _listener.Listen(64);
        Port = ((IPEndPoint)_listener.LocalEndPoint!).Port;
        new Thread(AcceptLoop) { IsBackground = true, Name = "hs-accept" }.Start();
    }

    private void AcceptLoop()
    {
        while (!_cts.IsCancellationRequested)
        {
            Socket s;
            try { s = _listener.Accept(); }
            catch { if (_cts.IsCancellationRequested) return; Thread.Sleep(50); continue; }
            new Thread(() => Handle(s)) { IsBackground = true, Name = "hs-conn" }.Start();
        }
    }

    private void Handle(Socket s)
    {
        try
        {
            SocketIo.Tune(s);
            var magic = SocketIo.ReadExact(s, 8);
            if (magic.AsSpan().SequenceEqual(Proto.DatMagic)) DataStream(s);
            else if (magic.AsSpan().SequenceEqual(Proto.CtlMagic)) Control(s);
        }
        catch { /* A stranger or a dropped stream; the session reports its own failures. */ }
        finally { s.Dispose(); }
    }

    private void Control(Socket s)
    {
        using var ch = SecureChannel.AsReceiver(s);
        var (type, r) = ch.Receive();
        if (type != Proto.Offer) return;
        byte kind = r.U8(); int streams = r.U8(), chunk = r.I32(); var id = r.Raw(16); var name = r.Str(); int n = r.I32();
        if (n < 0 || n > r.Remaining / 10) throw new TransferException("Malformed offer");
        var files = new List<ManifestEntry>(n);
        for (int i = 0; i < n; i++) files.Add(new ManifestEntry(r.Str(), r.I64()));
        if (streams < 1 || streams > Proto.MaxStreams) throw new TransferException("Malformed offer");
        var layout = new Layout(files, chunk); bool test = kind == Proto.KindSpeedTest;

        var a = new Active { Ctl = ch, Layout = layout, MaxStreams = streams, Offer = new IncomingOffer(name, ch.Keys.Code, test, files, layout.TotalBytes) };
        bool busy; lock (_l) { busy = _active != null; if (!busy) _active = a; }
        if (busy) { ch.Send(Proto.Decline, new WireWriter().Str("This device is busy with another transfer").ToArray()); return; }

        string? failure = null; // reported last, once the next transfer can be accepted
        try
        {
            var reader = new Thread(() => ReadControl(a)) { IsBackground = true, Name = "hs-ctl" }; reader.Start();
            var pump = new Thread(() => Pump(a)) { IsBackground = true, Name = "hs-ack" }; pump.Start();

            var ask = _ev.OnOfferAsync(a.Offer, a.Stop.Token);
            int w = Task.WaitAny(ask, a.Done.Task, Task.Delay(Proto.AcceptTimeoutMs));
            if (w == 1) a.Done.Task.GetAwaiter().GetResult();
            if (w == 2 || !ask.GetAwaiter().GetResult())
            {
                ch.Send(Proto.Decline, new WireWriter().Str(w == 2 ? "No one accepted the transfer" : "Declined").ToArray());
                if (w == 2) failure = "The request timed out";
                Drain(a, reader); return;
            }

            try { if (!test) a.Store = new IncomingStore(_dest(), layout, id); }
            catch (Exception e) { ch.Send(Proto.Decline, new WireWriter().Str(e.Message).ToArray()); Drain(a, reader); throw; }

            a.SessionId = BinaryPrimitives.ReadInt64BigEndian(RandomNumberGenerator.GetBytes(8));
            var map = a.Store?.Map.ToArray() ?? Array.Empty<byte>();
            if (a.Store != null) for (int i = 0; i < layout.ChunkCount; i++) if (a.Store.Map.Has(i)) a.Resumed += layout.ChunkLength(i);
            lock (_l) a.Accepted = true;
            ch.Send(Proto.Accept, new WireWriter().I64(a.SessionId).I32(map.Length).Raw(map).ToArray());
            if (a.Store is { Map.Full: true }) a.Done.TrySetResult();

            using var boost = new WifiBoost();
            a.Done.Task.GetAwaiter().GetResult();
            double secs = a.Meter.Seconds;
            a.Store?.Finish();
            FlushAcks(a);
            // Counted from the layout: another thread may not have added its last chunk yet.
            long bytes = test ? Interlocked.Read(ref a.Moved) : layout.TotalBytes - a.Resumed;
            ch.Send(Proto.Complete, new WireWriter().I64(bytes).I64((long)(secs * 1000)).ToArray());
            _ev.OnFinished(a.Offer, new TransferResult(bytes, secs, a.Store?.SavedPaths ?? Array.Empty<string>()));
            Drain(a, reader);
        }
        catch (Exception e)
        {
            try { ch.Send(Proto.Cancel, new WireWriter().Str(e is TransferException ? e.Message : "The receiver had a problem: " + e.Message).ToArray()); } catch { }
            failure = e.Message;
        }
        finally { a.Dispose(); WaitStreams(a); a.Store?.Dispose(); lock (_l) _active = null; if (failure != null) _ev.OnFailed(failure); }
    }

    private static void Drain(Active a, Thread reader) => reader.Join(3000); // let the sender read our last message first
    private static void WaitStreams(Active a)
    {
        for (int i = 0; i < 100; i++) { lock (a.Streams) if (a.Streams.Count == 0) return; Thread.Sleep(20); }
    }

    private static void ReadControl(Active a)
    {
        try
        {
            while (true)
            {
                var (t, r) = a.Ctl.Receive();
                if (t == Proto.Cancel) { a.Fail(new TransferException("Cancelled by the sender")); a.Stop.Cancel(); return; }
                if (t == Proto.End && a.Offer.IsSpeedTest) a.Done.TrySetResult();
            }
        }
        catch (Exception e) { a.Fail(new TransferException("Connection to the sender was lost", e)); try { a.Stop.Cancel(); } catch { } }
    }

    private void Pump(Active a)
    {
        long beat = 0;
        try
        {
            while (!a.Stop.IsCancellationRequested)
            {
                Thread.Sleep(50);
                bool sent = FlushAcks(a); long now = Environment.TickCount64;
                if (sent) beat = now; else if (now - beat > 1000) { a.Ctl.Send(Proto.Ping); beat = now; }
                if (a.Accepted && a.Meter.Seconds > 0 && !a.Done.Task.IsCompleted)
                {
                    long m = Interlocked.Read(ref a.Moved);
                    _ev.OnProgress(a.Meter.Sample(m, a.Resumed + m, a.Offer.TotalBytes));
                }
            }
        }
        catch { }
    }

    private static bool FlushAcks(Active a)
    {
        lock (a.Acks)
        {
            if (a.Acks.IsEmpty) return false;
            var l = new List<int>(); while (l.Count < 100_000 && a.Acks.TryDequeue(out int i)) l.Add(i);
            var w = new WireWriter().I32(l.Count); foreach (int i in l) w.I32(i);
            a.Ctl.Send(Proto.Ack, w.ToArray()); return true;
        }
    }

    private void DataStream(Socket s)
    {
        var head = SocketIo.ReadExact(s, 44);
        long sid = BinaryPrimitives.ReadInt64BigEndian(head); int stream = BinaryPrimitives.ReadInt32BigEndian(head.AsSpan(8));
        Active? a; lock (_l) a = _active is { Accepted: true } x && x.SessionId == sid ? x : null;
        if (a == null || !CryptographicOperations.FixedTimeEquals(head.AsSpan(12), a.Ctl.Keys.StreamAuth(sid, stream))) return;
        // A stream id is a key: accepting one twice would reuse nonces.
        lock (a.Streams)
        {
            if (a.Stop.IsCancellationRequested || a.Streams.Count >= a.MaxStreams + 4 || !a.Ids.Add(stream)) return;
            a.Streams.Add(s);
        }
        try
        {
            using var gcm = new GcmStream(a.Ctl.Keys.Derive("hs2 data " + stream));
            var h = new byte[8]; int cs = a.Layout.ChunkSize;
            var buf = GC.AllocateUninitializedArray<byte>(cs + GcmStream.Tag); var plain = GC.AllocateUninitializedArray<byte>(cs);
            s.ReceiveTimeout = 0; // idle streams are normal; the control channel watches the link
            while (SocketIo.ReadFull(s, h))
            {
                int chunk = BinaryPrimitives.ReadInt32BigEndian(h), len = BinaryPrimitives.ReadInt32BigEndian(h.AsSpan(4));
                bool ok = a.Store == null ? len > 0 && len <= cs : chunk >= 0 && chunk < a.Layout.ChunkCount && len == a.Layout.ChunkLength(chunk);
                if (!ok) throw new TransferException("Malformed data from the sender");
                a.Meter.Start();
                if (!SocketIo.ReadFull(s, buf.AsSpan(0, len + GcmStream.Tag))) return;
                gcm.Open(buf.AsSpan(0, len), buf.AsSpan(len, GcmStream.Tag), plain.AsSpan(0, len), h);
                if (a.Store != null)
                {
                    if (!a.Store.Map.Has(chunk))
                    {
                        try { a.Store.Write(chunk, plain.AsSpan(0, len)); }
                        catch (Exception e) when (e is IOException or UnauthorizedAccessException) { a.Fail(new TransferException("Could not save the file: " + e.Message, e)); return; }
                        if (a.Store.Map.Set(chunk)) { Interlocked.Add(ref a.Moved, len); a.Store.Commit(chunk); }
                    }
                }
                else Interlocked.Add(ref a.Moved, len);
                a.Acks.Enqueue(chunk);
                if (a.Store is { Map.Full: true }) a.Done.TrySetResult();
            }
        }
        finally { lock (a.Streams) a.Streams.Remove(s); }
    }

    public void CancelCurrent()
    {
        Active? a; lock (_l) a = _active;
        a?.Fail(new TransferException("Cancelled by the receiver"));
    }

    public void Dispose() { _cts.Cancel(); CancelCurrent(); _listener.Dispose(); }
}
