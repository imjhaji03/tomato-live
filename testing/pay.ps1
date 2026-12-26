param(
    [Parameter(Mandatory)][guid] $OrderId,
    [Parameter(Mandatory)][decimal] $Amount,
    [int] $Port = 8080,
    [switch] $Https
)
$ErrorActionPreference = 'Stop'
if ($Amount -le 0 -or $Port -lt 1 -or $Port -gt 65535) { throw 'Invalid amount or port' }
$secret = $env:PAYMENT_WEBHOOK_SECRET
if (!$secret) {
    $entry = Get-Content -LiteralPath (Join-Path $PSScriptRoot '../.env') |
        Where-Object { $_ -match '^PAYMENT_WEBHOOK_SECRET=' } | Select-Object -First 1
    if ($entry) { $secret = $entry.Split('=',2)[1].Trim().Trim('"').Trim("'") }
}
if (!$secret) { throw 'Configure PAYMENT_WEBHOOK_SECRET locally' }
$body = @{id="local-$OrderId"; type='payment.succeeded'; data=@{order_id="$OrderId"; amount=$Amount}} |
    ConvertTo-Json -Depth 3 -Compress
$timestamp = [DateTimeOffset]::UtcNow.ToUnixTimeSeconds()
$utf8 = [Text.Encoding]::UTF8
$signature = [Convert]::ToHexString([Security.Cryptography.HMACSHA256]::HashData(
    $utf8.GetBytes($secret), $utf8.GetBytes("$timestamp.$body"))).ToLowerInvariant()
$scheme = if ($Https) { 'https' } else { 'http' }
Invoke-RestMethod -Method Post -Uri "${scheme}://127.0.0.1:$Port/api/payments/webhook" -ContentType 'application/json' `
    -Headers @{'X-Signature'="t=$timestamp,v1=$signature"} -Body $utf8.GetBytes($body) -MaximumRedirection 0
