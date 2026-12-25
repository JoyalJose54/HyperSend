using System.Collections.Concurrent;
using System.Net;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using System.Text;

namespace HyperSend.Core.Session;

public sealed record Peer(string Id, string Name, string Kind, string Host, int Port, string Link, int Rank);

/// <summary>Finds devices with HyperSend open, on every link at once: Wi-Fi, hotspot or USB tethering.</summary>
public sealed class Discovery : IDisposable
{
    private readonly string _id, _name, _kind; private readonly int _tcp, _udp; private readonly UdpClient? _server; private readonly CancellationTokenSource _cts = new();
    /// <summary>False when the port is taken, so other devices cannot see this one.</summary>
    public bool Visible => _server != null;

    public Discovery(string id, string name, string kind, int tcpPort = Proto.TcpPort, int udpPort = Proto.UdpPort)
    {
        _id = id; _name = name.ReplaceLineEndings(" "); _kind = kind; _tcp = tcpPort; _udp = udpPort;
        try { _server = new UdpClient(new IPEndPoint(IPAddress.Any, udpPort)); IgnoreResets(_server); } catch (SocketException) { }
        if (_server != null) _ = Respond();
    }

    private static void IgnoreResets(UdpClient u)
    {
        if (OperatingSystem.IsWindows()) u.Client.IOControl(unchecked((int)0x9800000C), new byte[4], null); // SIO_UDP_CONNRESET
    }

    private async Task Respond()
    {
        var reply = Encoding.UTF8.GetBytes($"HS2!\n{_id}\n{_name}\n{_kind}\n{_tcp}");
        while (!_cts.IsCancellationRequested)
            try
            {
                var r = await _server!.ReceiveAsync(_cts.Token);
                var p = Encoding.UTF8.GetString(r.Buffer).Split('\n');
                if (p[0] == "HS2?" && p.Length > 1 && p[1] != _id) await _server.SendAsync(reply, r.RemoteEndPoint, _cts.Token);
            }
            catch (OperationCanceledException) { return; }
            catch (ObjectDisposedException) { return; }
            catch (SocketException) { }
    }

    /// <summary>One round of searching. Each device appears once, on its fastest link.</summary>
    public async Task<IReadOnlyList<Peer>> ScanAsync(int waitMs = 700, CancellationToken ct = default)
    {
        var found = new ConcurrentBag<Peer>(); var ask = Encoding.UTF8.GetBytes($"HS2?\n{_id}");
        await Task.WhenAll(Links().Select(async l =>
        {
            try
            {
                using var u = new UdpClient(new IPEndPoint(l.Address, 0)) { EnableBroadcast = true }; IgnoreResets(u);
                foreach (var t in l.Targets) try { await u.SendAsync(ask, new IPEndPoint(t, _udp), ct); } catch (SocketException) { }
                using var cts = CancellationTokenSource.CreateLinkedTokenSource(ct); cts.CancelAfter(waitMs);
                while (true)
                {
                    var r = await u.ReceiveAsync(cts.Token); var p = Encoding.UTF8.GetString(r.Buffer).Split('\n');
                    if (p.Length >= 5 && p[0] == "HS2!" && p[1] != _id && int.TryParse(p[4], out int port) && port is > 0 and < 65536)
                        found.Add(new Peer(p[1], p[2], p[3], r.RemoteEndPoint.Address.ToString(), port, l.Name, l.Rank));
                }
            }
            catch (OperationCanceledException) { }
            catch (SocketException) { }
        }));
        return found.GroupBy(p => p.Id).Select(g => g.OrderByDescending(p => p.Rank).First()).OrderBy(p => p.Name).ToList();
    }

    private sealed record Link(IPAddress Address, IPAddress[] Targets, string Name, int Rank);
    private static IEnumerable<Link> Links()
    {
        foreach (var ni in NetworkInterface.GetAllNetworkInterfaces())
        {
            if (ni.OperationalStatus != OperationalStatus.Up || ni.NetworkInterfaceType == NetworkInterfaceType.Loopback) continue;
            var ip = ni.GetIPProperties(); string d = ni.Description;
            bool usb = d.Contains("NDIS", StringComparison.OrdinalIgnoreCase) || d.Contains("NCM", StringComparison.OrdinalIgnoreCase);
            bool wifi = ni.NetworkInterfaceType == NetworkInterfaceType.Wireless80211;
            foreach (var a in ip.UnicastAddresses.Where(a => a.Address.AddressFamily == AddressFamily.InterNetwork))
            {
                var t = new List<IPAddress> { IPAddress.Broadcast }; byte[] x = a.Address.GetAddressBytes(), m = a.IPv4Mask.GetAddressBytes();
                for (int i = 0; i < 4; i++) x[i] |= (byte)~m[i];
                t.Add(new IPAddress(x));
                // On a phone hotspot or USB tether the gateway is the phone itself.
                t.AddRange(ip.GatewayAddresses.Select(g => g.Address).Where(g => g.AddressFamily == AddressFamily.InterNetwork));
                yield return new Link(a.Address, t.Distinct().ToArray(), usb ? "USB" : wifi ? "Wi-Fi" : "Network", usb ? 3 : wifi ? 2 : 1);
            }
        }
    }

    public void Dispose() { _cts.Cancel(); _server?.Dispose(); }
}
