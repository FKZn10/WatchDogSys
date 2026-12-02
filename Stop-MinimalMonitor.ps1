$ErrorActionPreference = 'Stop'
foreach ($name in @('minimal-java', 'minimal-db')) {
    $file = Join-Path $PSScriptRoot "run\$name.json"
    if (!(Test-Path -LiteralPath $file)) { continue }
    $record = Get-Content -LiteralPath $file -Raw | ConvertFrom-Json
    $process = Get-Process -Id $record.Pid -ErrorAction SilentlyContinue
    if ($process -and $process.Path -eq $record.Exe -and
        $process.StartTime.ToUniversalTime().Ticks -eq ([datetime]$record.StartTime).ToUniversalTime().Ticks) {
        if ($name -eq 'minimal-db') {
            $credential = Import-Clixml -LiteralPath (Join-Path $PSScriptRoot 'private\minimal-db-root.credential.xml')
            $oldPassword = $env:MYSQL_PWD
            try {
                $env:MYSQL_PWD = $credential.GetNetworkCredential().Password
                $mysqlAdmin = Join-Path (Split-Path $record.Exe) 'mysqladmin.exe'
                & $mysqlAdmin --no-defaults --protocol=TCP --host=127.0.0.1 "--port=$($record.Port)" --user=root shutdown
                if ($LASTEXITCODE -ne 0) { throw 'MySQL 正常关闭失败' }
            } finally { $env:MYSQL_PWD = $oldPassword }
        } else { Stop-Process -Id $process.Id }
    }
    Remove-Item -LiteralPath $file
}