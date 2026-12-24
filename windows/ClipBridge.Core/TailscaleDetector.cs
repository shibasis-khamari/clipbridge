using System.ComponentModel;
using System.Diagnostics;
using System.Net;
using System.Net.NetworkInformation;
using System.Net.Sockets;

namespace ClipBridge.Core;

/// <summary>
/// Detects the local Tailscale IPv4 address in the CGNAT range (<c>100.64.0.0/10</c>).
/// </summary>
public static class TailscaleDetector
{
    private const int CliTimeoutMs = 2000;
    private const string DefaultWindowsTailscaleExe = @"C:\Program Files\Tailscale\tailscale.exe";

    /// <summary>
    /// Returns <c>true</c> if <paramref name="ip"/> is an IPv4 address within <c>100.64.0.0/10</c>.
    /// </summary>
    public static bool IsTailscaleAddress(IPAddress ip)
    {
        ArgumentNullException.ThrowIfNull(ip);

        if (ip.AddressFamily != AddressFamily.InterNetwork)
        {
            return false;
        }

        var bytes = ip.GetAddressBytes();
        return bytes.Length == 4 && bytes[0] == 100 && (bytes[1] & 0xC0) == 64;
    }

    /// <summary>
    /// Detects the active Tailscale IPv4 address by inspecting active network interfaces first,
    /// falling back to <c>tailscale ip -4</c> with a 2-second timeout.
    /// </summary>
    public static string? DetectTailscaleIpv4()
    {
        var fromNic = DetectFromNetworkInterfaces();
        if (fromNic is not null)
        {
            return fromNic;
        }

        return DetectFromCli();
    }

    private static string? DetectFromNetworkInterfaces()
    {
        NetworkInterface[] interfaces;
        try
        {
            interfaces = NetworkInterface.GetAllNetworkInterfaces();
        }
        catch (NetworkInformationException)
        {
            return null;
        }

        IPAddress? fallbackMatch = null;

        foreach (var nic in interfaces)
        {
            if (nic.OperationalStatus != OperationalStatus.Up)
            {
                continue;
            }

            var isNamedTailscale =
                nic.Name.Contains("Tailscale", StringComparison.OrdinalIgnoreCase) ||
                nic.Description.Contains("Tailscale", StringComparison.OrdinalIgnoreCase);

            UnicastIPAddressInformationCollection addresses;
            try
            {
                addresses = nic.GetIPProperties().UnicastAddresses;
            }
            catch (NetworkInformationException)
            {
                continue;
            }

            foreach (var unicast in addresses)
            {
                if (!IsTailscaleAddress(unicast.Address))
                {
                    continue;
                }

                if (isNamedTailscale)
                {
                    return unicast.Address.ToString();
                }

                fallbackMatch ??= unicast.Address;
            }
        }

        return fallbackMatch?.ToString();
    }

    private static string? DetectFromCli()
    {
        var candidates = File.Exists(DefaultWindowsTailscaleExe)
            ? new[] { "tailscale", DefaultWindowsTailscaleExe }
            : new[] { "tailscale" };

        foreach (var exe in candidates)
        {
            var result = TryRunTailscaleIp(exe);
            if (result is not null)
            {
                return result;
            }
        }

        return null;
    }

    private static string? TryRunTailscaleIp(string executable)
    {
        try
        {
            using var process = new Process
            {
                StartInfo = new ProcessStartInfo
                {
                    FileName = executable,
                    Arguments = "ip -4",
                    RedirectStandardOutput = true,
                    RedirectStandardError = true,
                    UseShellExecute = false,
                    CreateNoWindow = true
                }
            };

            if (!process.Start())
            {
                return null;
            }

            var stdoutTask = process.StandardOutput.ReadToEndAsync();
            var stderrTask = process.StandardError.ReadToEndAsync();

            if (!process.WaitForExit(CliTimeoutMs))
            {
                try
                {
                    process.Kill(entireProcessTree: true);
                }
                catch (InvalidOperationException)
                {
                }

                return null;
            }

            if (process.ExitCode != 0)
            {
                return null;
            }

            var output = stdoutTask.GetAwaiter().GetResult();
            _ = stderrTask.IsCompleted;

            foreach (var rawLine in output.Split(['\r', '\n'], StringSplitOptions.RemoveEmptyEntries))
            {
                var line = rawLine.Trim();
                if (IPAddress.TryParse(line, out var ip) && IsTailscaleAddress(ip))
                {
                    return ip.ToString();
                }
            }
        }
        catch (Exception ex) when (ex is Win32Exception or InvalidOperationException or IOException)
        {
            return null;
        }

        return null;
    }
}
