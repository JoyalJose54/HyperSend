# HyperSend Windows Firewall Setup (PowerShell)
# Configures Windows Defender Firewall to allow transfers (TCP 5000) and discovery (UDP 5001) from the local network only.

$isAdmin = ([Security.Principal.WindowsPrincipal][Security.Principal.WindowsIdentity]::GetCurrent()).IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)

if (-not $isAdmin) {
    Write-Warning "Administrative permissions required. Relaunching as Administrator..."
    Start-Process powershell -Verb RunAs -ArgumentList "-NoProfile -ExecutionPolicy Bypass -File `"$PSCommandPath`""
    exit
}

Write-Host "Configuring Windows Defender Firewall for HyperSend..." -ForegroundColor Cyan

try {
    Remove-NetFirewallRule -DisplayName "HyperSend Direct Transfer" -ErrorAction SilentlyContinue
    Remove-NetFirewallRule -DisplayName "HyperSend Discovery" -ErrorAction SilentlyContinue
    New-NetFirewallRule -DisplayName "HyperSend Discovery" -Direction Inbound -Action Allow -Protocol UDP -LocalPort 5001 -RemoteAddress LocalSubnet -Profile Any -Description "Lets nearby devices find this PC." | Out-Null
    New-NetFirewallRule -DisplayName "HyperSend Direct Transfer" `
                        -Direction Inbound `
                        -Action Allow `
                        -Protocol TCP `
                        -LocalPort 5000 `
                        -RemoteAddress LocalSubnet `
                        -Profile Any `
                        -Description "Allows incoming P2P file transfers over Wi-Fi 6 hotspot and USB links for HyperSend."
    Write-Host "[SUCCESS] HyperSend firewall rule installed successfully!" -ForegroundColor Green
} catch {
    Write-Error "Failed to install firewall rule: $_"
}

Read-Host -Prompt "Press Enter to exit"

