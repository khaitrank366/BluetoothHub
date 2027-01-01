# BluetoothHub Windows Client v0.5.0
# Two-way switching: btaudio on Windows + HTTP/Accessibility on Android.

param(
    [ValidateSet("Discover", "Health", "Status", "Disconnect", "Connect", "DisconnectWindows", "ConnectPhone", "SwitchToLaptop", "SwitchToPhone", "Toggle")]
    [string]$Action = "Health",

    [string]$BtaudioPath = "C:\Tools\btaudio\btaudio.exe"
)

$DiscoveryPort = 8766
$DiscoveryMessage = "BLUETOOTHHUB_DISCOVER_V1"

# Windows Bluetooth controller configuration.
$script:BtaudioPath = $BtaudioPath
$script:SonyDeviceName = "WH-XB700"

# ---------------------------------------
# 1. Get active Wi-Fi network
# ---------------------------------------


# ---------------------------------------
# 1. Get all active IPv4 discovery networks
# ---------------------------------------

function Get-DiscoveryNetworks {

    $adapters = @(
        Get-NetAdapter -IncludeHidden -ErrorAction Stop
    )

    $ipAddresses = @(
        Get-NetIPAddress -AddressFamily IPv4 -ErrorAction Stop |
        Where-Object {
            $_.IPAddress -notmatch '^(127\.|169\.254\.|0\.|224\.)' -and
            $_.PrefixLength -ge 1 -and
            $_.PrefixLength -le 30
        }
    )

    $candidates = @()

    foreach ($ipAddress in $ipAddresses) {

        $adapter = $adapters |
        Where-Object {
            [int]$_.ifIndex -eq [int]$ipAddress.InterfaceIndex
        } |
        Select-Object -First 1

        if (-not $adapter -or $adapter.Status -ne "Up") {
            continue
        }

        $interface = [string]$adapter.Name
        $description = [string]$adapter.InterfaceDescription

        $identity = "$interface $description"

        # Exclude irrelevant virtual/tunnel interfaces.
        # Keep Microsoft Wi-Fi Direct Virtual Adapter.
        if ($identity -match '(?i)loopback|teredo|wan miniport|cloudflare|warp|vpn|hyper-v|wsl|kernel debug|bluetooth.*personal area|6to4') {
            continue
        }

        # Prioritize Mobile Hotspot, then Wi-Fi, then Ethernet.
        $priority = 3

        if ($description -match '(?i)wi-fi direct') {
            $priority = 0
        }
        elseif ($identity -match '(?i)wi-?fi|wlan|wireless') {
            $priority = 1
        }
        elseif ($identity -match '(?i)ethernet') {
            $priority = 2
        }

        $candidates += [PSCustomObject]@{
            Interface      = $interface
            Description    = $description
            InterfaceIndex = $ipAddress.InterfaceIndex
            IP             = $ipAddress.IPAddress
            Prefix         = [int]$ipAddress.PrefixLength
            Priority       = $priority
        }
    }

    return @(
        $candidates |
        Sort-Object -Property Priority, Interface, IP
    )
}


# ---------------------------------------
# 2. Calculate subnet broadcast address
# ---------------------------------------

function Get-BroadcastAddress(
    [string]$IPAddress,
    [int]$PrefixLength
) {

    $ipBytes = [System.Net.IPAddress]::Parse(
        $IPAddress
    ).GetAddressBytes()

    if ($PrefixLength -lt 1 -or $PrefixLength -gt 30) {
        throw "Unsupported IPv4 subnet prefix: $PrefixLength"
    }

    $broadcastBytes = New-Object byte[] 4

    for ($i = 0; $i -lt 4; $i++) {

        $bits = [Math]::Max(
            0,
            [Math]::Min(8, $PrefixLength - ($i * 8))
        )

        if ($bits -eq 0) {
            $mask = 0
        }
        elseif ($bits -eq 8) {
            $mask = 255
        }
        else {
            $mask = (255 -shl (8 - $bits)) -band 255
        }

        $hostMask = 255 -bxor $mask

        $broadcastBytes[$i] = [byte](
            ([int]$ipBytes[$i]) -bor $hostMask
        )
    }

    return ([System.Net.IPAddress]::new(
            $broadcastBytes
        )).ToString()
}

# ---------------------------------------
# 3. Discover BluetoothHub using UDP
# Multi-interface discovery
# ---------------------------------------

function Find-BluetoothHub {

    $networks = @(Get-DiscoveryNetworks)

    if ($networks.Count -eq 0) {
        throw "No active IPv4 network interface available for discovery."
    }

    $bytes = [System.Text.Encoding]::UTF8.GetBytes(
        $DiscoveryMessage
    )

    Write-Host ""
    Write-Host "Available discovery interfaces:" -ForegroundColor Cyan

    $networks | ForEach-Object {
        Write-Host " - $($_.Interface): $($_.IP)/$($_.Prefix)"
    }

    foreach ($network in $networks) {

        $udp = $null

        try {

            $broadcastIP = Get-BroadcastAddress `
                -IPAddress $network.IP `
                -PrefixLength $network.Prefix

            Write-Host ""
            Write-Host "========================================"
            Write-Host "Discovery Interface : $($network.Interface)"
            Write-Host "Windows IP          : $($network.IP)"
            Write-Host "Broadcast IP        : $broadcastIP"
            Write-Host "========================================"

            # Bind UDP socket to the specific interface.
            $localEndpoint = [System.Net.IPEndPoint]::new(
                [System.Net.IPAddress]::Parse($network.IP),
                0
            )

            $udp = [System.Net.Sockets.UdpClient]::new(
                $localEndpoint
            )

            $udp.EnableBroadcast = $true
            $udp.Client.ReceiveTimeout = 2000

            $target = [System.Net.IPEndPoint]::new(
                [System.Net.IPAddress]::Parse($broadcastIP),
                $DiscoveryPort
            )

            for ($attempt = 1; $attempt -le 3; $attempt++) {

                Write-Host "Discovery attempt $attempt/3 via $($network.Interface)..."

                $null = $udp.Send(
                    $bytes,
                    $bytes.Length,
                    $target
                )

                $remote = [System.Net.IPEndPoint]::new(
                    [System.Net.IPAddress]::Any,
                    0
                )

                try {

                    $responseBytes = $udp.Receive([ref]$remote)

                }
                catch [System.Net.Sockets.SocketException] {

                    if (
                        $_.Exception.SocketErrorCode -eq
                        [System.Net.Sockets.SocketError]::TimedOut
                    ) {
                        Write-Host "No response on $($network.Interface)."
                        continue
                    }

                    Write-Host "UDP receive error: $($_.Exception.Message)"
                    break
                }

                $response = [System.Text.Encoding]::UTF8.GetString(
                    $responseBytes
                )

                if ($response -notmatch "BLUETOOTHHUB_HERE") {
                    Write-Host "Invalid discovery response."
                    continue
                }

                if ($response -notmatch '(?m)^httpPort=(\d+)\s*$') {
                    Write-Host "Invalid HTTP port response."
                    continue
                }

                $httpPort = [int]$Matches[1]

                $device = "Unknown"

                if ($response -match '(?m)^device=(.+)$') {
                    $device = $Matches[1].Trim()
                }

                $version = "Unknown"

                if ($response -match '(?m)^version=(.+)$') {
                    $version = $Matches[1].Trim()
                }

                Write-Host ""
                Write-Host "BluetoothHub discovered!" -ForegroundColor Green

                Write-Host "Device    : $device"
                Write-Host "IP        : $($remote.Address)"
                Write-Host "HTTP Port : $httpPort"
                Write-Host "Version   : $version"
                Write-Host "Interface : $($network.Interface)"

                return [PSCustomObject]@{
                    IP          = $remote.Address.ToString()
                    Port        = $httpPort
                    Device      = $device
                    Version     = $version
                    Interface   = $network.Interface
                    WindowsIP   = $network.IP
                    BroadcastIP = $broadcastIP
                }
            }
        }
        catch {

            Write-Host "Interface failed: $($network.Interface)" -ForegroundColor Yellow
            Write-Host $_.Exception.Message
        }
        finally {

            if ($null -ne $udp) {
                $udp.Close()
            }
        }
    }

    throw "BluetoothHub discovery timeout. Tried $($networks.Count) network interface(s)."
}


# ---------------------------------------
# 4. Android HTTP API
# ---------------------------------------

function Test-BluetoothHubHealth($Hub) {

    $uri = "http://$($Hub.IP):$($Hub.Port)/health"

    Write-Host ""
    Write-Host "Checking HTTP Server..."

    try {

        $result = Invoke-RestMethod `
            -Uri $uri `
            -Method GET `
            -TimeoutSec 5

        Write-Host ""
        Write-Host "BluetoothHub is ONLINE!" `
            -ForegroundColor Green

        $result | Format-List | Out-Host

        return $true
    }
    catch {

        Write-Host "HTTP Health Check Failed!" `
            -ForegroundColor Red

        Write-Host $_.Exception.Message

        return $false
    }
}

function Get-BluetoothHubStatus($Hub) {

    $uri = "http://$($Hub.IP):$($Hub.Port)/api/v1/bluetooth/status"

    return Invoke-RestMethod `
        -Uri $uri `
        -Method GET `
        -TimeoutSec 5
}

function ConvertTo-BluetoothMac {

    param(
        [AllowNull()]
        [string]$Address
    )

    if ([string]::IsNullOrWhiteSpace($Address)) {
        return $null
    }

    $hex = ($Address -replace '[^0-9A-Fa-f]', '').ToUpperInvariant()

    if ($hex -notmatch '^[0-9A-F]{12}$') {
        return $null
    }

    $octets = @(
        for ($index = 0; $index -lt 12; $index += 2) {
            $hex.Substring($index, 2)
        }
    )

    return ($octets -join ':')
}

function ConvertTo-BluetoothNameKey {

    param(
        [AllowNull()]
        [string]$Name
    )

    if ([string]::IsNullOrWhiteSpace($Name)) {
        return ''
    }

    $value = ($Name.Trim() -replace '\s+', ' ')
    $value = $value -replace '^(?i)LE_', ''

    return $value.ToUpperInvariant()
}

function Get-WindowsBluetoothPnPInventory {

    $devices = @(
        Get-PnpDevice -Class Bluetooth -ErrorAction Stop
    )

    $records = @(
        foreach ($device in $devices) {

            $instanceId = [string]$device.InstanceId

            if ($instanceId -match '^(?:BTHENUM|BTHLE)\\DEV_([0-9A-F]{12})\\') {

                $rawMac = $Matches[1]
                $mac = ConvertTo-BluetoothMac -Address $rawMac

                if ($mac) {
                    [PSCustomObject]@{
                        MAC        = $mac
                        Name       = ([string]$device.FriendlyName).Trim()
                        PnPStatus  = [string]$device.Status
                        InstanceId = $instanceId
                    }
                }
            }
        }
    )

    if ($records.Count -eq 0) {
        throw "Windows Bluetooth PnP did not expose any BTHENUM/BTHLE device MAC addresses."
    }

    return @(
        $records |
        Group-Object -Property MAC |
        ForEach-Object {

            $names = @(
                $_.Group |
                ForEach-Object { $_.Name } |
                Where-Object { -not [string]::IsNullOrWhiteSpace($_) } |
                Sort-Object -Unique
            )

            [PSCustomObject]@{
                MAC           = $_.Name
                Names         = $names
                PnPNodeCount  = $_.Count
                InstanceIds   = @($_.Group | ForEach-Object { $_.InstanceId })
            }
        }
    )
}

function Get-BtaudioInventory {

    $result = Invoke-BtaudioCommand -Arguments @("list") -Quiet

    if ($result.ExitCode -ne 0) {
        throw (
            "btaudio list failed with exit code {0}. Output: {1}" -f
            $result.ExitCode,
            $result.Output
        )
    }

    $rows = @(
        foreach ($line in ($result.Output -split '\r?\n')) {

            if ($line -match '^\s*(?<Name>.+?)\s{2,}(?<Status>Connected|Disconnected)\s{2,}(?<Type>\S+)\s*$') {

                [PSCustomObject]@{
                    Name    = $Matches['Name'].Trim()
                    Status  = $Matches['Status']
                    Type    = $Matches['Type']
                    RawLine = $line.Trim()
                }
            }
        }
    )

    if ($rows.Count -eq 0) {
        throw "btaudio list returned no recognizable device rows. Output: $($result.Output)"
    }

    return $rows
}

function Resolve-SelectedBluetoothDevice {

    param(
        [Parameter(Mandatory = $true)]
        $Hub
    )

    # Android Global Selected Device is the source of truth for which
    # physical Bluetooth device this resolver must identify.
    $phoneStatus = Get-BluetoothHubStatus -Hub $Hub

    if (-not [bool]$phoneStatus.available) {
        throw "Bluetooth is unavailable on Fold3."
    }

    if (-not [bool]$phoneStatus.selected) {
        throw "No Global Selected Device is configured on Fold3."
    }

    if (-not [bool]$phoneStatus.found) {
        throw "The Global Selected Device was not found in Fold3 Bluetooth inventory."
    }

    if (-not [bool]$phoneStatus.bonded) {
        throw "The Global Selected Device is not bonded on Fold3."
    }

    $mac = ConvertTo-BluetoothMac -Address ([string]$phoneStatus.selectedDeviceAddress)

    if (-not $mac) {
        throw "Fold3 returned an invalid or empty selectedDeviceAddress."
    }

    # PnP may expose several devnodes (LE, Classic, AVRCP, profiles) for one
    # physical device. Group by MAC before resolving the audio endpoint.
    $pnpInventory = @(Get-WindowsBluetoothPnPInventory)
    $pnpMatches = @(
        $pnpInventory |
        Where-Object { $_.MAC -eq $mac }
    )

    if ($pnpMatches.Count -eq 0) {
        throw "Selected device MAC $mac was not found in Windows Bluetooth PnP inventory."
    }

    if ($pnpMatches.Count -gt 1) {
        throw "Windows PnP returned multiple grouped records for MAC $mac. Resolution is ambiguous."
    }

    $pnpNameKeys = @(
        $pnpMatches[0].Names |
        ForEach-Object { ConvertTo-BluetoothNameKey -Name $_ } |
        Where-Object { -not [string]::IsNullOrWhiteSpace($_) } |
        Sort-Object -Unique
    )

    if ($pnpNameKeys.Count -eq 0) {
        throw "Windows PnP found MAC $mac but did not provide a usable FriendlyName."
    }

    # btaudio is the authoritative source for Windows connection state.
    # Its names are joined to PnP names only after the exact MAC match.
    $windowsInventory = @(Get-BtaudioInventory)
    $windowsMatches = @(
        $windowsInventory |
        Where-Object {
            $_.Type -ieq 'Audio' -and
            $pnpNameKeys -contains (ConvertTo-BluetoothNameKey -Name $_.Name)
        }
    )

    if ($windowsMatches.Count -eq 0) {
        throw (
            "PnP resolved MAC {0} to [{1}], but btaudio has no matching Audio row." -f
            $mac,
            ($pnpMatches[0].Names -join ' | ')
        )
    }

    if ($windowsMatches.Count -gt 1) {
        $candidateNames = ($windowsMatches | ForEach-Object { $_.Name } | Sort-Object -Unique) -join ' | '
        throw "MAC $mac matched multiple btaudio Audio rows [$candidateNames]. Resolution is ambiguous."
    }

    $windowsDevice = $windowsMatches[0]
    $androidConnected = (
        [bool]$phoneStatus.a2dpConnected -or
        [bool]$phoneStatus.headsetConnected -or
        ([string]$phoneStatus.status -ieq 'CONNECTED')
    )
    $windowsConnected = ([string]$windowsDevice.Status -ieq 'Connected')

    if ($windowsConnected -and $androidConnected) {
        $activeEndpoint = 'BOTH_CONNECTED'
    }
    elseif ($windowsConnected) {
        $activeEndpoint = 'WINDOWS_ONLY'
    }
    elseif ($androidConnected) {
        $activeEndpoint = 'ANDROID_ONLY'
    }
    else {
        $activeEndpoint = 'NEITHER_CONNECTED'
    }

    return [PSCustomObject]@{
        Resolution            = 'EXACT_MAC'
        MAC                   = $mac
        AndroidDeviceName     = [string]$phoneStatus.selectedDeviceName
        AndroidBonded         = [bool]$phoneStatus.bonded
        AndroidStatus         = [string]$phoneStatus.status
        AndroidA2dpConnected  = [bool]$phoneStatus.a2dpConnected
        AndroidHfpConnected   = [bool]$phoneStatus.headsetConnected
        AndroidConnected      = $androidConnected
        WindowsDeviceName     = [string]$windowsDevice.Name
        WindowsStatus         = [string]$windowsDevice.Status
        WindowsConnected      = $windowsConnected
        WindowsPnPNames       = ($pnpMatches[0].Names -join ' | ')
        WindowsPnPNodeCount   = [int]$pnpMatches[0].PnPNodeCount
        ActiveEndpoint        = $activeEndpoint
    }
}

function Test-BluetoothHubDisconnected($Hub) {

    $status = Get-BluetoothHubStatus $Hub

    if (-not $status.found) {
        throw "Sony WH-XB700 was not found in Fold3 Bluetooth status."
    }

    if (-not $status.bonded) {
        throw "Sony WH-XB700 is no longer bonded on Fold3."
    }

    return (
        $status.status -eq "DISCONNECTED" -and
        -not [bool]$status.a2dpConnected -and
        -not [bool]$status.headsetConnected
    )
}

function Wait-BluetoothHubDisconnected(
    $Hub,
    [int]$TimeoutSeconds = 15
) {

    $deadline = [DateTime]::UtcNow.AddSeconds($TimeoutSeconds)
    $attempt = 0

    Write-Host ""
    Write-Host "Waiting for Sony WH-XB700 to disconnect..."

    while ([DateTime]::UtcNow -lt $deadline) {

        $attempt++

        try {

            $status = Get-BluetoothHubStatus $Hub

            if (-not $status.found) {

                Write-Host "Sony WH-XB700 not found on Fold3!" `
                    -ForegroundColor Red

                return $false
            }

            if (-not $status.bonded) {

                Write-Host "Sony WH-XB700 is no longer bonded!" `
                    -ForegroundColor Red

                return $false
            }

            if (
                $status.status -eq "DISCONNECTED" -and
                -not [bool]$status.a2dpConnected -and
                -not [bool]$status.headsetConnected
            ) {

                Write-Host ""
                Write-Host "Sony WH-XB700 disconnected from Fold3!" `
                    -ForegroundColor Green

                Write-Host "Bonded: $($status.bonded)"
                Write-Host "A2DP: $($status.a2dpConnected)"
                Write-Host "HFP: $($status.headsetConnected)"

                return $true
            }

            Write-Host (
                "[{0}] Still connected - A2DP={1}, HFP={2}" -f `
                    $attempt,
                $status.a2dpConnected,
                $status.headsetConnected
            )

        }
        catch {

            Write-Host "Status check failed, retrying..."
        }

        Start-Sleep -Seconds 1
    }

    Write-Host ""
    Write-Host "Disconnect timeout after $TimeoutSeconds seconds!" `
        -ForegroundColor Red

    return $false
}

function Invoke-BluetoothHubDisconnect($Hub) {

    $uri = "http://$($Hub.IP):$($Hub.Port)/api/v1/bluetooth/disconnect"

    Write-Host ""
    Write-Host "Sending disconnect request..."

    try {

        $response = Invoke-RestMethod `
            -Uri $uri `
            -Method POST `
            -TimeoutSec 10

        if ($response.status -ne "accepted") {

            Write-Host "Fold3 rejected disconnect request!" `
                -ForegroundColor Red

            return $false
        }

        Write-Host "Request accepted by Fold3!" `
            -ForegroundColor Green

        return Wait-BluetoothHubDisconnected `
            -Hub $Hub `
            -TimeoutSeconds 15

    }
    catch {

        Write-Host "Disconnect request failed!" `
            -ForegroundColor Red

        Write-Host $_.Exception.Message

        return $false
    }
}

function Test-BluetoothHubConnected($Hub) {

    $status = Get-BluetoothHubStatus $Hub

    if (-not $status.found) {
        throw "Sony WH-XB700 was not found in Fold3 Bluetooth status."
    }

    if (-not $status.bonded) {
        throw "Sony WH-XB700 is not bonded on Fold3."
    }

    return (
        [bool]$status.a2dpConnected -and
        [bool]$status.headsetConnected
    )
}

function Wait-BluetoothHubConnected(
    $Hub,
    [int]$TimeoutSeconds = 120
) {

    $deadline = [DateTime]::UtcNow.AddSeconds($TimeoutSeconds)
    $attempt = 0
    $lastStatus = $null

    Write-Host ""
    Write-Host "Waiting for Sony WH-XB700 to connect to Fold3..."
    Write-Host "Tap the BluetoothHub notification once if Bluetooth Settings does not open automatically."

    while ([DateTime]::UtcNow -lt $deadline) {

        $attempt++

        try {

            $status = Get-BluetoothHubStatus $Hub
            $lastStatus = $status

            if (-not $status.found) {
                Write-Host "Sony WH-XB700 was not found on Fold3!" `
                    -ForegroundColor Red
                return $false
            }

            if (-not $status.bonded) {
                Write-Host "Sony WH-XB700 is no longer bonded on Fold3!" `
                    -ForegroundColor Red
                return $false
            }

            if (
                [bool]$status.a2dpConnected -and
                [bool]$status.headsetConnected
            ) {

                Write-Host ""
                Write-Host "Sony WH-XB700 connected to Fold3!" `
                    -ForegroundColor Green

                Write-Host "Bonded: $($status.bonded)"
                Write-Host "A2DP: $($status.a2dpConnected)"
                Write-Host "HFP: $($status.headsetConnected)"

                return $true
            }

            Write-Host (
                "[{0}] Waiting - A2DP={1}, HFP={2}, Status={3}" -f
                $attempt,
                $status.a2dpConnected,
                $status.headsetConnected,
                $status.status
            )
        }
        catch {

            Write-Host (
                "[{0}] Android status check failed: {1}" -f
                $attempt,
                $_.Exception.Message
            )
        }

        Start-Sleep -Seconds 1
    }

    Write-Host ""
    Write-Host "Fold3 connection timeout after $TimeoutSeconds seconds!" `
        -ForegroundColor Red

    if ($lastStatus) {
        $lastStatus | Format-List | Out-Host
    }

    return $false
}

function Invoke-BluetoothHubConnect(
    $Hub,
    [int]$TimeoutSeconds = 120
) {

    if (Test-BluetoothHubConnected $Hub) {
        Write-Host "Sony WH-XB700 is already connected to Fold3." `
            -ForegroundColor Green
        return $true
    }

    $uri = "http://$($Hub.IP):$($Hub.Port)/api/v1/bluetooth/connect"

    Write-Host ""
    Write-Host "Sending connect request to Fold3..."

    try {

        $response = Invoke-RestMethod `
            -Uri $uri `
            -Method POST `
            -TimeoutSec 10

        if ($response.status -ne "accepted") {

            Write-Host "Fold3 rejected connect request!" `
                -ForegroundColor Red

            return $false
        }

        Write-Host "Connect request accepted by Fold3!" `
            -ForegroundColor Green

        return Wait-BluetoothHubConnected `
            -Hub $Hub `
            -TimeoutSeconds $TimeoutSeconds

    }
    catch {

        Write-Host "Connect request failed!" `
            -ForegroundColor Red

        Write-Host $_.Exception.Message

        return $false
    }
}

# ---------------------------------------
# 5. Windows Bluetooth control via btaudio
# ---------------------------------------

function Invoke-BtaudioCommand {

    [CmdletBinding()]
    param(
        [Parameter(Mandatory = $true)]
        [ValidateNotNullOrEmpty()]
        [string[]]$Arguments,

        [switch]$Quiet
    )

    if (-not (Test-Path -LiteralPath $script:BtaudioPath -PathType Leaf)) {
        throw "btaudio.exe was not found at '$script:BtaudioPath'. Install it or pass -BtaudioPath."
    }

    # Capture stdout and stderr together so the native exit code and diagnostics
    # can be handled consistently by the caller. Arguments is mandatory so a
    # parameter-name mismatch cannot silently invoke btaudio with no subcommand.
    $nativeOutput = @(& $script:BtaudioPath @Arguments 2>&1)
    $exitCode = $LASTEXITCODE

    if ($null -eq $exitCode) {
        $exitCode = 0
    }

    $outputText = (
        $nativeOutput |
        ForEach-Object { "$_" }
    ) -join [Environment]::NewLine

    if (-not $Quiet -and -not [string]::IsNullOrWhiteSpace($outputText)) {
        Write-Host $outputText
    }

    return [PSCustomObject]@{
        ExitCode = [int]$exitCode
        Output   = $outputText
    }
}

function Get-BtaudioDeviceStatus(
    [string]$DeviceName = $script:SonyDeviceName
) {

    $result = Invoke-BtaudioCommand -Arguments @("list") -Quiet

    if ($result.ExitCode -ne 0) {
        throw (
            "btaudio list failed with exit code {0}. Output: {1}" -f
            $result.ExitCode,
            $result.Output
        )
    }

    # Expected btaudio row:
    # WH-XB700               Connected     Audio
    # Match the complete device-name column so LE_WH-XB700 and AVRCP
    # transport entries cannot be mistaken for the headset.
    $pattern = '^\s*' + [regex]::Escape($DeviceName) +
    '\s+(?<Status>Connected|Disconnected)(?:\s+(?<Type>\S+))?\s*$'

    foreach ($line in ($result.Output -split '\r?\n')) {

        if ($line -match $pattern) {

            $parsedStatus = $Matches["Status"]
            $parsedType = $Matches["Type"]

            return [PSCustomObject]@{
                Name    = $DeviceName
                Status  = $parsedStatus
                Type    = $parsedType
                RawLine = $line.Trim()
            }
        }
    }

    throw (
        "btaudio list did not return a recognizable status row for '{0}'. Output: {1}" -f
        $DeviceName,
        $result.Output
    )
}

function Get-SonyAudioStatus {

    $device = Get-BtaudioDeviceStatus -DeviceName $script:SonyDeviceName

    return [PSCustomObject]@{
        Device  = $device.Name
        Status  = $device.Status.ToUpperInvariant()
        Type    = $device.Type
        Overall = $device.Status.ToUpperInvariant()
    }
}

function Wait-SonyHeadphonesConnected(
    [int]$TimeoutSeconds = 30
) {

    $deadline = [DateTime]::UtcNow.AddSeconds($TimeoutSeconds)
    $attempt = 0
    $lastStatus = $null

    Write-Host ""
    Write-Host "Waiting for Sony WH-XB700 Bluetooth connection..."

    while ([DateTime]::UtcNow -lt $deadline) {

        $attempt++

        try {

            $lastStatus = Get-SonyAudioStatus

            if ($lastStatus.Overall -eq "CONNECTED") {

                Write-Host ""
                Write-Host "Sony WH-XB700 connected to Windows!" `
                    -ForegroundColor Green

                $lastStatus | Format-List | Out-Host

                return $true
            }

            Write-Host (
                "[{0}] Waiting - Bluetooth={1}" -f
                $attempt,
                $lastStatus.Overall
            )
        }
        catch {

            Write-Host (
                "[{0}] btaudio status check failed: {1}" -f
                $attempt,
                $_.Exception.Message
            )
        }

        Start-Sleep -Seconds 1
    }

    Write-Host ""
    Write-Host "Windows connection timeout after $TimeoutSeconds seconds!" `
        -ForegroundColor Red

    if ($lastStatus) {
        $lastStatus | Format-List | Out-Host
    }

    return $false
}

function Wait-SonyHeadphonesDisconnected(
    [int]$TimeoutSeconds = 15
) {

    $deadline = [DateTime]::UtcNow.AddSeconds($TimeoutSeconds)
    $attempt = 0
    $lastStatus = $null

    Write-Host ""
    Write-Host "Waiting for Sony WH-XB700 to disconnect from Windows..."

    while ([DateTime]::UtcNow -lt $deadline) {

        $attempt++

        try {

            $lastStatus = Get-SonyAudioStatus

            if ($lastStatus.Overall -eq "DISCONNECTED") {

                Write-Host ""
                Write-Host "Sony WH-XB700 disconnected from Windows!" `
                    -ForegroundColor Green

                $lastStatus | Format-List | Out-Host

                return $true
            }

            Write-Host (
                "[{0}] Still connected - Bluetooth={1}" -f
                $attempt,
                $lastStatus.Overall
            )
        }
        catch {

            Write-Host (
                "[{0}] btaudio status check failed: {1}" -f
                $attempt,
                $_.Exception.Message
            )
        }

        Start-Sleep -Seconds 1
    }

    Write-Host ""
    Write-Host "Windows disconnection timeout after $TimeoutSeconds seconds!" `
        -ForegroundColor Red

    if ($lastStatus) {
        $lastStatus | Format-List | Out-Host
    }

    return $false
}

function Connect-SonyHeadphones(
    [int]$TimeoutSeconds = 30
) {

    Write-Host ""
    Write-Host "=== WINDOWS: CONNECT SONY WH-XB700 VIA BTAUDIO ===" `
        -ForegroundColor Cyan

    $currentStatus = Get-SonyAudioStatus

    if ($currentStatus.Overall -eq "CONNECTED") {

        Write-Host "Sony WH-XB700 is already connected to Windows." `
            -ForegroundColor Green

        return $true
    }

    Write-Host "Invoking btaudio connect..."

    $command = Invoke-BtaudioCommand -Arguments @(
        "connect",
        $script:SonyDeviceName
    )

    if ($command.ExitCode -ne 0) {
        throw (
            "btaudio connect failed with exit code {0}. {1}" -f
            $command.ExitCode,
            $command.Output
        )
    }

    Write-Host "btaudio connect command submitted (exit code 0)." `
        -ForegroundColor Green

    return Wait-SonyHeadphonesConnected `
        -TimeoutSeconds $TimeoutSeconds
}

function Disconnect-SonyHeadphones(
    [int]$TimeoutSeconds = 15
) {

    Write-Host ""
    Write-Host "=== WINDOWS: DISCONNECT SONY WH-XB700 VIA BTAUDIO ===" `
        -ForegroundColor Cyan

    $currentStatus = Get-SonyAudioStatus

    if ($currentStatus.Overall -eq "DISCONNECTED") {

        Write-Host "Sony WH-XB700 is already disconnected from Windows." `
            -ForegroundColor Green

        return $true
    }

    Write-Host "Invoking btaudio disconnect..."

    $command = Invoke-BtaudioCommand -Arguments @(
        "disconnect",
        $script:SonyDeviceName
    )

    if ($command.ExitCode -ne 0) {
        throw (
            "btaudio disconnect failed with exit code {0}. {1}" -f
            $command.ExitCode,
            $command.Output
        )
    }

    Write-Host "btaudio disconnect command submitted (exit code 0)." `
        -ForegroundColor Green

    return Wait-SonyHeadphonesDisconnected `
        -TimeoutSeconds $TimeoutSeconds
}

# ---------------------------------------
# 8. Switch the headset from Fold3 to laptop
# ---------------------------------------

function Switch-ToLaptop($Hub) {

    Write-Host ""
    Write-Host "========================================" -ForegroundColor Cyan
    Write-Host "       SWITCH SONY WH-XB700 TO LAPTOP"
    Write-Host "========================================" -ForegroundColor Cyan

    # Confirm the Android endpoint is reachable before changing anything.
    if (-not (Test-BluetoothHubHealth $Hub)) {
        throw "Fold3 BluetoothHub is not healthy. Switch aborted."
    }

    # Preflight the Windows controller before disconnecting the phone.
    # This prevents leaving the headset disconnected if btaudio is missing
    # or cannot read the paired WH-XB700 device.
    Write-Host ""
    Write-Host "Checking Windows btaudio controller..."
    $windowsStatus = Get-SonyAudioStatus
    Write-Host "Windows WH-XB700 status: $($windowsStatus.Overall)"

    # Idempotency: do not ask Fold3 to disconnect if it is already disconnected.
    Write-Host ""
    Write-Host "Checking current Fold3 Bluetooth status..."

    $phoneAlreadyDisconnected = Test-BluetoothHubDisconnected $Hub

    if ($phoneAlreadyDisconnected) {

        Write-Host "Fold3 is already disconnected from WH-XB700." `
            -ForegroundColor Green
    }
    else {

        Write-Host "WH-XB700 is connected to Fold3. Requesting disconnect..."

        if (-not (Invoke-BluetoothHubDisconnect $Hub)) {
            throw "Fold3 did not confirm disconnection. Windows Connect was not attempted."
        }
    }

    # Only connect on Windows after Fold3 has confirmed disconnection.
    if (-not (Connect-SonyHeadphones -TimeoutSeconds 30)) {
        throw "btaudio did not confirm that WH-XB700 connected to Windows."
    }

    # Final cross-device check: Fold3 must remain disconnected after Windows connects.
    if (-not (Test-BluetoothHubDisconnected $Hub)) {
        throw "Windows connected, but Fold3 no longer reports WH-XB700 as disconnected."
    }

    Write-Host "Fold3 remains disconnected." -ForegroundColor Green

    Write-Host ""
    Write-Host "========================================" -ForegroundColor Green
    Write-Host " SWITCH TO LAPTOP: SUCCESS" -ForegroundColor Green
    Write-Host " WH-XB700 is connected to Windows." -ForegroundColor Green
    Write-Host "========================================" -ForegroundColor Green

    return $true
}

# ---------------------------------------
# 9. Switch the headset from laptop to Fold3
# ---------------------------------------

function Switch-ToPhone($Hub) {

    Write-Host ""
    Write-Host "========================================" -ForegroundColor Cyan
    Write-Host "        SWITCH SONY WH-XB700 TO FOLD3"
    Write-Host "========================================" -ForegroundColor Cyan

    # Confirm Android API availability before changing Windows audio state.
    if (-not (Test-BluetoothHubHealth $Hub)) {
        throw "Fold3 BluetoothHub is not healthy. Switch aborted."
    }

    # Preflight both sides. Never disconnect Windows if the phone no longer
    # has the paired target device available.
    Write-Host ""
    Write-Host "Checking Fold3 Bluetooth status..."
    $phoneStatus = Get-BluetoothHubStatus $Hub

    if (-not $phoneStatus.found) {
        throw "Sony WH-XB700 was not found on Fold3. Windows was not disconnected."
    }

    if (-not $phoneStatus.bonded) {
        throw "Sony WH-XB700 is not bonded on Fold3. Windows was not disconnected."
    }

    Write-Host "Fold3 status: $($phoneStatus.status)"
    Write-Host "A2DP: $($phoneStatus.a2dpConnected)"
    Write-Host "HFP: $($phoneStatus.headsetConnected)"

    Write-Host ""
    Write-Host "Checking Windows btaudio controller..."
    $windowsStatus = Get-SonyAudioStatus
    Write-Host "Windows WH-XB700 status: $($windowsStatus.Overall)"

    # Disconnect Windows first so the headset is free for Fold3.
    if ($windowsStatus.Overall -eq "CONNECTED") {

        Write-Host ""
        Write-Host "WH-XB700 is connected to Windows. Disconnecting..."

        if (-not (Disconnect-SonyHeadphones -TimeoutSeconds 15)) {
            throw "Windows did not confirm disconnection. Fold3 Connect was not attempted."
        }
    }
    else {
        Write-Host "WH-XB700 is already disconnected from Windows." `
            -ForegroundColor Green
    }

    # Avoid issuing a redundant request if both audio profiles are already up.
    if (Test-BluetoothHubConnected $Hub) {

        Write-Host "WH-XB700 is already connected to Fold3." `
            -ForegroundColor Green
    }
    else {

        if (-not (Invoke-BluetoothHubConnect -Hub $Hub -TimeoutSeconds 120)) {
            throw "Fold3 did not confirm A2DP and HFP connection."
        }
    }

    # Final cross-device verification.
    $finalWindowsStatus = Get-SonyAudioStatus
    if ($finalWindowsStatus.Overall -ne "DISCONNECTED") {
        throw "Fold3 connected, but Windows still reports WH-XB700 connected."
    }

    if (-not (Test-BluetoothHubConnected $Hub)) {
        throw "Final Fold3 verification failed: A2DP and HFP are not both connected."
    }

    Write-Host "Windows remains disconnected." -ForegroundColor Green

    Write-Host ""
    Write-Host "========================================" -ForegroundColor Green
    Write-Host " SWITCH TO FOLD3: SUCCESS" -ForegroundColor Green
    Write-Host " WH-XB700 is connected to Fold3." -ForegroundColor Green
    Write-Host "========================================" -ForegroundColor Green

    return $true
}



# ---------------------------------------
# 10. Toggle between Laptop and Fold3
# ---------------------------------------

function Switch-Toggle($Hub) {

    Write-Host ""
    Write-Host "========================================" -ForegroundColor Cyan
    Write-Host "       BLUETOOTHHUB ONE-CLICK TOGGLE"
    Write-Host "========================================" -ForegroundColor Cyan

    Write-Host "`nChecking current device states..."

    # Get current status from both endpoints.
    $windowsStatus = Get-SonyAudioStatus
    $phoneStatus = Get-BluetoothHubStatus $Hub

    if (-not $phoneStatus.found) {
        throw "WH-XB700 not found on Fold3."
    }

    if (-not $phoneStatus.bonded) {
        throw "WH-XB700 is not bonded on Fold3."
    }

    $windowsConnected = (
        $windowsStatus.Overall -eq "CONNECTED"
    )

    $phoneConnected = (
        [bool]$phoneStatus.a2dpConnected -or
        [bool]$phoneStatus.headsetConnected -or
        ([string]$phoneStatus.status).ToUpperInvariant() -eq "CONNECTED"
    )

    Write-Host ""
    Write-Host "=== CURRENT STATUS ===" -ForegroundColor Cyan

    Write-Host "Windows : $($windowsStatus.Overall)"
    Write-Host "Fold3   : $($phoneStatus.status)"

    # Case 1: Currently using Laptop -> switch to Fold3.
    if ($windowsConnected -and -not $phoneConnected) {

        Write-Host ""
        Write-Host "Current device: Windows Laptop" -ForegroundColor Yellow
        Write-Host "Switching to Fold3..." -ForegroundColor Cyan

        $result = Switch-ToPhone $Hub
        return $result
    }

    # Case 2: Currently using Fold3 -> switch to Laptop.
    if ($phoneConnected -and -not $windowsConnected) {

        Write-Host ""
        Write-Host "Current device: Samsung Fold3" -ForegroundColor Yellow
        Write-Host "Switching to Windows Laptop..." -ForegroundColor Cyan

        $result = Switch-ToLaptop $Hub
        return $result
    }

    # Case 3: Both devices connected -> ambiguous state.
    if ($windowsConnected -and $phoneConnected) {

        throw "Both devices report WH-XB700 connected. Toggle aborted for safety."
    }

    # Case 4: Both disconnected -> default to Laptop.
    Write-Host ""
    Write-Host "Headset is disconnected from both endpoints." -ForegroundColor Yellow
    Write-Host "Default destination: Windows Laptop"

    $result = Switch-ToLaptop $Hub
    return $result
}


# ---------------------------------------
# . Main
# ---------------------------------------

try {

    Write-Host "================================"
    Write-Host "      BluetoothHub Client"
    Write-Host "================================"

    switch ($Action) {

        "Discover" {

            $hub = Find-BluetoothHub

            Write-Host ""
            Write-Host "Discovery completed." -ForegroundColor Green
        }

        "Health" {

            $hub = Find-BluetoothHub

            if (-not (Test-BluetoothHubHealth $hub)) {
                exit 1
            }
        }

        "Status" {

            $hub = Find-BluetoothHub

            if (-not (Test-BluetoothHubHealth $hub)) {
                exit 1
            }

            Write-Host ""
            Write-Host "=== MAC-FIRST DEVICE RESOLUTION ===" -ForegroundColor Cyan

            $resolved = Resolve-SelectedBluetoothDevice -Hub $hub
            $resolved | Format-List | Out-Host
        }

        "Disconnect" {

            $hub = Find-BluetoothHub

            if (-not (Invoke-BluetoothHubDisconnect $hub)) {
                exit 1
            }
        }

        "Connect" {

            if (-not (Connect-SonyHeadphones -TimeoutSeconds 30)) {
                exit 1
            }
        }

        "DisconnectWindows" {

            if (-not (Disconnect-SonyHeadphones -TimeoutSeconds 15)) {
                exit 1
            }
        }

        "ConnectPhone" {

            $hub = Find-BluetoothHub

            if (-not (Test-BluetoothHubHealth $hub)) {
                exit 1
            }

            if (-not (Invoke-BluetoothHubConnect -Hub $hub -TimeoutSeconds 120)) {
                exit 1
            }
        }

        "SwitchToLaptop" {

            $hub = Find-BluetoothHub

            if (-not (Switch-ToLaptop $hub)) {
                exit 1
            }
        }

        "SwitchToPhone" {

            $hub = Find-BluetoothHub

            if (-not (Switch-ToPhone $hub)) {
                exit 1
            }
        }

        "Toggle" {

            $hub = Find-BluetoothHub

            if (-not (Test-BluetoothHubHealth $hub)) {
                exit 1
            }

            if (-not (Switch-Toggle $hub)) {
                exit 1
            }
        }
    }

}
catch {

    Write-Host ""
    Write-Host "BluetoothHub Error:" -ForegroundColor Red
    Write-Host $_.Exception.Message

    exit 1
}
