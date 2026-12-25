using System.Buffers.Binary;
using System.Net.Sockets;
using System.Text;

namespace HyperSend.Core.Session;

/// <summary>Constants shared with the Android engine (see protocol/PROTOCOL_V2.md).</summary>
public static class Proto
{
    public const int TcpPort = 5000;
    public const int UdpPort = 5001;
    public const int ChunkSize = 1024 * 1024;
    public const int MaxStreams = 16;
    public const int DefaultStreams = 6;
    public const int SocketBuffer = 4 * 1024 * 1024;
    public const int MaxControlFrame = 32 * 1024 * 1024;
    public const int LinkTimeoutMs = 15000;
    public const int AcceptTimeoutMs = 120000;

    public static readonly byte[] CtlMagic = Encoding.ASCII.GetBytes("HS_CTL2\0");
    public static readonly byte[] DatMagic = Encoding.ASCII.GetBytes("HS_DAT2\0");

    public const byte Offer = 1, Accept = 2, Decline = 3, Ack = 4, Complete = 5, Cancel = 6, End = 7, Ping = 8;
    public const byte KindFiles = 0, KindSpeedTest = 1;
}

public class TransferException : Exception
{
    public TransferException(string message, Exception? inner = null) : base(message, inner) { }
}

public sealed class WireWriter
{
    private readonly MemoryStream _ms = new();
    public WireWriter U8(byte v) { _ms.WriteByte(v); return this; }
    public WireWriter I32(int v) { Span<byte> b = stackalloc byte[4]; BinaryPrimitives.WriteInt32BigEndian(b, v); _ms.Write(b); return this; }
    public WireWriter I64(long v) { Span<byte> b = stackalloc byte[8]; BinaryPrimitives.WriteInt64BigEndian(b, v); _ms.Write(b); return this; }
    public WireWriter Raw(ReadOnlySpan<byte> v) { _ms.Write(v); return this; }
    public WireWriter Str(string s)
    {
        var b = Encoding.UTF8.GetBytes(s);
        if (b.Length > ushort.MaxValue) throw new TransferException("Name is too long");
        _ms.WriteByte((byte)(b.Length >> 8)); _ms.WriteByte((byte)b.Length); _ms.Write(b);
        return this;
    }
    public byte[] ToArray() => _ms.ToArray();
}

public sealed class WireReader
{
    private readonly byte[] _b; private int _p;
    public WireReader(byte[] b) { _b = b; }
    private ReadOnlySpan<byte> Take(int n)
    {
        if (n < 0 || n > _b.Length - _p) throw new TransferException("Malformed message from the other device");
        var s = _b.AsSpan(_p, n); _p += n; return s;
    }
    public int Remaining => _b.Length - _p;
    public byte U8() => Take(1)[0];
    public int I32() => BinaryPrimitives.ReadInt32BigEndian(Take(4));
    public long I64() => BinaryPrimitives.ReadInt64BigEndian(Take(8));
    public byte[] Raw(int n) => Take(n).ToArray();
    public string Str() { var l = Take(2); int n = (l[0] << 8) | l[1]; return Encoding.UTF8.GetString(Take(n)); }
}

internal static class SocketIo
{
    public static void Tune(Socket s)
    {
        s.NoDelay = true;
        s.SendBufferSize = Proto.SocketBuffer;
        s.SendTimeout = Proto.LinkTimeoutMs;
        s.ReceiveTimeout = Proto.LinkTimeoutMs;
    }

    public static Socket Connect(string host, int port, int timeoutMs, CancellationToken ct)
    {
        var s = new Socket(AddressFamily.InterNetwork, SocketType.Stream, ProtocolType.Tcp);
        try
        {
            Tune(s);
            using var cts = CancellationTokenSource.CreateLinkedTokenSource(ct);
            cts.CancelAfter(timeoutMs);
            s.ConnectAsync(host, port, cts.Token).AsTask().GetAwaiter().GetResult();
            return s;
        }
        catch { s.Dispose(); throw; }
    }

    public static void SendAll(Socket s, ReadOnlySpan<byte> data)
    {
        while (data.Length > 0) data = data[s.Send(data)..];
    }

    /// <summary>Fills the buffer. Returns false only on a clean end before the first byte.</summary>
    public static bool ReadFull(Socket s, Span<byte> buf)
    {
        int got = 0;
        while (got < buf.Length)
        {
            int n = s.Receive(buf[got..]);
            if (n == 0) { if (got == 0) return false; throw new TransferException("Connection closed unexpectedly"); }
            got += n;
        }
        return true;
    }

    public static byte[] ReadExact(Socket s, int n)
    {
        var b = new byte[n];
        if (n > 0 && !ReadFull(s, b)) throw new TransferException("The other device closed the connection");
        return b;
    }
}
