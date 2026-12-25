using System.Buffers.Binary;
using System.Net.Sockets;
using System.Security.Cryptography;
using System.Text;

namespace HyperSend.Core.Session;

/// <summary>
/// Ephemeral P-256 key exchange with a commitment, so a man in the middle cannot
/// steer the 6-digit code both users compare. Every session has fresh keys.
/// </summary>
public sealed class SessionKeys
{
    private readonly byte[] _prk, _transcript;
    public string Code { get; }

    public SessionKeys(byte[] shared, byte[] commit, byte[] pubR, byte[] nonceR, byte[] pubS, byte[] nonceS)
    {
        _transcript = SHA256.HashData(commit.Concat(pubR).Concat(nonceR).Concat(pubS).Concat(nonceS).ToArray());
        _prk = HKDF.Extract(HashAlgorithmName.SHA256, shared, nonceS.Concat(nonceR).ToArray());
        uint n = BinaryPrimitives.ReadUInt32BigEndian(Derive("hs2 sas")) & 0x7fffffff;
        Code = (n % 1_000_000).ToString("D6");
    }

    public byte[] Derive(string label) =>
        HKDF.Expand(HashAlgorithmName.SHA256, _prk, 32, Encoding.UTF8.GetBytes(label).Concat(_transcript).ToArray());

    public byte[] StreamAuth(long sessionId, int streamId)
    {
        var m = new byte[12];
        BinaryPrimitives.WriteInt64BigEndian(m, sessionId);
        BinaryPrimitives.WriteInt32BigEndian(m.AsSpan(8), streamId);
        return HMACSHA256.HashData(Derive("hs2 auth"), m);
    }
}

/// <summary>AES-256-GCM with a counter nonce. One instance per key and direction.</summary>
public sealed class GcmStream : IDisposable
{
    public const int Tag = 16;
    private readonly AesGcm _aes; private readonly byte[] _nonce = new byte[12]; private ulong _counter;
    public GcmStream(byte[] key) { _aes = new AesGcm(key, Tag); }
    private byte[] Next() { BinaryPrimitives.WriteUInt64BigEndian(_nonce.AsSpan(4), _counter++); return _nonce; }
    public void Seal(ReadOnlySpan<byte> plain, Span<byte> cipher, Span<byte> tag, ReadOnlySpan<byte> aad) => _aes.Encrypt(Next(), plain, cipher, tag, aad);
    public void Open(ReadOnlySpan<byte> cipher, ReadOnlySpan<byte> tag, Span<byte> plain, ReadOnlySpan<byte> aad) => _aes.Decrypt(Next(), cipher, tag, plain, aad);
    public void Dispose() => _aes.Dispose();
}

/// <summary>Encrypted, ordered message channel used for the offer, acks and completion.</summary>
public sealed class SecureChannel : IDisposable
{
    private readonly Socket _s; private readonly GcmStream _tx, _rx; private readonly object _txLock = new();
    public SessionKeys Keys { get; }
    public Socket Socket => _s;

    private SecureChannel(Socket s, SessionKeys k, bool sender)
    {
        _s = s; Keys = k;
        _tx = new GcmStream(k.Derive(sender ? "hs2 ctl s2r" : "hs2 ctl r2s"));
        _rx = new GcmStream(k.Derive(sender ? "hs2 ctl r2s" : "hs2 ctl s2r"));
    }

    public static SecureChannel AsSender(Socket s)
    {
        using var ec = ECDiffieHellman.Create(ECCurve.NamedCurves.nistP256);
        byte[] pub = Export(ec), nonce = RandomNumberGenerator.GetBytes(16);
        byte[] commit = SHA256.HashData(pub.Concat(nonce).ToArray());
        SocketIo.SendAll(s, Proto.CtlMagic.Concat(commit).ToArray());
        byte[] peerPub = SocketIo.ReadExact(s, 65), peerNonce = SocketIo.ReadExact(s, 16);
        SocketIo.SendAll(s, pub.Concat(nonce).ToArray());
        return new SecureChannel(s, new SessionKeys(Agree(ec, peerPub), commit, peerPub, peerNonce, pub, nonce), true);
    }

    /// <summary>The caller has already consumed the 8-byte magic.</summary>
    public static SecureChannel AsReceiver(Socket s)
    {
        byte[] commit = SocketIo.ReadExact(s, 32);
        using var ec = ECDiffieHellman.Create(ECCurve.NamedCurves.nistP256);
        byte[] pub = Export(ec), nonce = RandomNumberGenerator.GetBytes(16);
        SocketIo.SendAll(s, pub.Concat(nonce).ToArray());
        byte[] peerPub = SocketIo.ReadExact(s, 65), peerNonce = SocketIo.ReadExact(s, 16);
        if (!CryptographicOperations.FixedTimeEquals(commit, SHA256.HashData(peerPub.Concat(peerNonce).ToArray())))
            throw new TransferException("Security check failed: the other device changed its key");
        return new SecureChannel(s, new SessionKeys(Agree(ec, peerPub), commit, pub, nonce, peerPub, peerNonce), false);
    }

    private static byte[] Export(ECDiffieHellman ec)
    {
        var q = ec.ExportParameters(false).Q;
        return new byte[] { 4 }.Concat(q.X!).Concat(q.Y!).ToArray();
    }

    private static byte[] Agree(ECDiffieHellman ec, byte[] peer)
    {
        if (peer[0] != 4) throw new TransferException("Invalid key from the other device");
        // Import validates that the point is on the curve.
        using var other = ECDiffieHellman.Create(new ECParameters
        {
            Curve = ECCurve.NamedCurves.nistP256,
            Q = new ECPoint { X = peer[1..33], Y = peer[33..65] }
        });
        return ec.DeriveRawSecretAgreement(other.PublicKey);
    }

    public void Send(byte type, byte[]? body = null)
    {
        int len = 1 + (body?.Length ?? 0);
        var plain = new byte[len]; plain[0] = type; body?.CopyTo(plain, 1);
        var frame = new byte[4 + len + GcmStream.Tag];
        BinaryPrimitives.WriteInt32BigEndian(frame, len + GcmStream.Tag);
        lock (_txLock)
        {
            _tx.Seal(plain, frame.AsSpan(4, len), frame.AsSpan(4 + len), frame.AsSpan(0, 4));
            SocketIo.SendAll(_s, frame);
        }
    }

    public (byte type, WireReader body) Receive()
    {
        var head = SocketIo.ReadExact(_s, 4);
        int n = BinaryPrimitives.ReadInt32BigEndian(head);
        if (n < GcmStream.Tag + 1 || n > Proto.MaxControlFrame) throw new TransferException("Malformed message from the other device");
        var c = SocketIo.ReadExact(_s, n);
        var p = new byte[n - GcmStream.Tag];
        try { _rx.Open(c.AsSpan(0, p.Length), c.AsSpan(p.Length), p, head); }
        catch (CryptographicException e) { throw new TransferException("Message failed its security check", e); }
        return (p[0], new WireReader(p[1..]));
    }

    public void Dispose() { _s.Dispose(); lock (_txLock) _tx.Dispose(); }
}
