[CmdletBinding()]
param(
    [switch]$DatabaseOnly,
    [switch]$NoBrowser,
    [string]$ExternalDbUrl = $env:MONITOR_DB_URL
)

$ErrorActionPreference = 'Stop'
$root = $PSScriptRoot
$bundle = Join-Path $root 'minimal'
$run = Join-Path $root 'run'
$logs = Join-Path $root 'logs'
$private = Join-Path $root 'private'
$data = Join-Path $root 'data\mysql-minimal'
$dbPort = 13307
$webPort = 18080

function Resolve-MysqlBin {
    if ($env:WATCHDOG_MYSQL_BIN -and (Test-Path -LiteralPath (Join-Path $env:WATCHDOG_MYSQL_BIN 'mysqld.exe'))) {
        return $env:WATCHDOG_MYSQL_BIN
    }
    $cmd = Get-Command mysqld.exe -ErrorAction SilentlyContinue
    if ($cmd) {
        $dir = Split-Path -Parent $cmd.Source
        if (Test-Path -LiteralPath (Join-Path $dir 'mysql.exe')) { return $dir }
    }
    foreach ($base in @('C:\Program Files\MySQL', 'D:\MySQL')) {
        if (Test-Path -LiteralPath $base) {
            $found = Get-ChildItem -LiteralPath $base -Directory -Filter 'MySQL Server*' -ErrorAction SilentlyContinue |
                Sort-Object Name -Descending |
                ForEach-Object { Join-Path $_.FullName 'bin' } |
                Where-Object { (Test-Path -LiteralPath (Join-Path $_ 'mysqld.exe')) -and (Test-Path -LiteralPath (Join-Path $_ 'mysql.exe')) } |
                Select-Object -First 1
            if ($found) { return $found }
        }
    }
    return $null
}

function Test-Java17Plus($ExePath) {
    if (!$ExePath -or !(Test-Path -LiteralPath $ExePath)) { return $false }
    try {
        $verOut = & $ExePath -version 2>&1 | Out-String
        if ($verOut -match 'version "(\d+)') {
            return ([int]$Matches[1] -ge 17)
        }
    } catch {}
    return $false
}

function Resolve-JavaExe {
    foreach ($homeDir in @($env:WATCHDOG_JAVA_HOME, $env:JAVA_HOME)) {
        if ($homeDir) {
            $candidate = Join-Path $homeDir 'bin\java.exe'
            if (Test-Java17Plus $candidate) { return $candidate }
        }
    }
    $cmd = Get-Command java.exe -ErrorAction SilentlyContinue
    if ($cmd -and (Test-Java17Plus $cmd.Source)) { return $cmd.Source }

    $searchRoots = @(
        'C:\Program Files\Eclipse Adoptium',
        'C:\Program Files\Java',
        'C:\Program Files\Microsoft',
        (Join-Path $env:USERPROFILE '.jdks'),
        'D:\JAVA'
    )
    foreach ($sr in $searchRoots) {
        if (Test-Path -LiteralPath $sr) {
            $dirs = Get-ChildItem -LiteralPath $sr -Directory -ErrorAction SilentlyContinue | Sort-Object Name -Descending
            foreach ($d in $dirs) {
                $candidate = Join-Path $d.FullName 'bin\java.exe'
                if (Test-Java17Plus $candidate) { return $candidate }
            }
        }
    }
    return $null
}

$useExternalDb = ![string]::IsNullOrWhiteSpace($ExternalDbUrl)
$mysqlBin = if (!$useExternalDb) { Resolve-MysqlBin } else { $null }
if (!$useExternalDb) {
    if (!$mysqlBin) {
        throw '找不到 MySQL Server（mysqld.exe / mysql.exe），请安装 MySQL 8.x 或将 WATCHDOG_MYSQL_BIN 指向 MySQL 的 bin 目录；若使用已有 MySQL，请先设置 MONITOR_DB_URL'
    }
    $mysqlD = Join-Path $mysqlBin 'mysqld.exe'
    $mysql = Join-Path $mysqlBin 'mysql.exe'
}

$java = if (!$DatabaseOnly) { Resolve-JavaExe } else { $null }
if (!$DatabaseOnly -and !$java) {
    throw '找不到 Java 17 或更高版本，请安装 JDK 17/21 或将 JAVA_HOME 指向 JDK 17+ 目录'
}

New-Item -ItemType Directory -Force -Path $run, $logs, $private, $data | Out-Null

function Find-OwnedProcess($Name) {
    $file = Join-Path $run "$Name.json"
    if (!(Test-Path -LiteralPath $file)) { return $null }
    $record = Get-Content -LiteralPath $file -Raw | ConvertFrom-Json
    $process = Get-Process -Id $record.Pid -ErrorAction SilentlyContinue
    if ($process -and $process.Path -eq $record.Exe -and
        $process.StartTime.ToUniversalTime().Ticks -eq ([datetime]$record.StartTime).ToUniversalTime().Ticks) { return $process }
}

function Start-ServiceProcess($Name, $Exe, $Arguments, $Port) {
    if (Get-NetTCPConnection -State Listen -LocalPort $Port -ErrorAction SilentlyContinue) {
        throw "端口 $Port 已被其他程序占用，请先停止占用该端口的服务"
    }
    $process = Start-Process -FilePath $Exe -ArgumentList $Arguments -WindowStyle Hidden -PassThru -WorkingDirectory $bundle `
        -RedirectStandardOutput (Join-Path $logs "$Name.stdout.log") -RedirectStandardError (Join-Path $logs "$Name.stderr.log")
    @{
        Pid = $process.Id
        Exe = $Exe
        StartTime = $process.StartTime.ToString('o')
        Port = $Port
    } | ConvertTo-Json | Set-Content -LiteralPath (Join-Path $run "$Name.json") -Encoding UTF8
    return $process
}

function Read-OrCreateCredential($Name, $UserName) {
    $file = Join-Path $private "$Name.credential.xml"
    if (!(Test-Path -LiteralPath $file)) {
        $secret = [Guid]::NewGuid().ToString('N') + [Guid]::NewGuid().ToString('N')
        [pscredential]::new($UserName, (ConvertTo-SecureString $secret -AsPlainText -Force)) |
            Export-Clixml -LiteralPath $file
    }
    return Import-Clixml -LiteralPath $file
}

function Invoke-MonitorSql($Credential, $Sql, $Database = '', [switch]$InitialRoot, [switch]$Quiet) {
    $settings = @('--no-defaults','--protocol=TCP','--host=127.0.0.1',"--port=$dbPort",
        '--default-character-set=utf8mb4','--connect-timeout=2','--batch','--skip-column-names',
        "--user=$($Credential.UserName)")
    if ($Database) { $settings += "--database=$Database" }
    $oldPwd = $env:MYSQL_PWD
    $oldPreference = $ErrorActionPreference
    $oldEncoding = $OutputEncoding
    try {
        $env:MYSQL_PWD = if (!$InitialRoot) { $Credential.GetNetworkCredential().Password } else { $null }
        $ErrorActionPreference = 'Continue'
        $OutputEncoding = [Text.UTF8Encoding]::new($false)
        $output = $Sql | & $mysql @settings 2>&1
        $code = $LASTEXITCODE
    } finally {
        $env:MYSQL_PWD = $oldPwd
        $ErrorActionPreference = $oldPreference
        $OutputEncoding = $oldEncoding
    }
    if ($code -ne 0) {
        if ($Quiet) { return }
        $detail = [regex]::Match([string]($output -join ' '), 'ERROR [0-9]+( \([A-Z0-9]+\))?( at line [0-9]+)?').Value
        throw "四表库 SQL 执行失败 $detail"
    }
    return $output
}

function Wait-ForMonitor($Process) {
    for ($i=0; $i -lt 70; $i++) {
        if ($Process.HasExited) { throw 'Java 已退出，请查看 logs\minimal-java.stdout.log 或 logs\minimal-java.stderr.log' }
        try {
            $result = Invoke-RestMethod "http://127.0.0.1:$webPort/health" -TimeoutSec 2
            if ($result.status -eq 'UP') { return }
        } catch {}
        Start-Sleep -Milliseconds 500
    }
    throw '后端启动超时，请查看 logs\minimal-java.stdout.log'
}

if (!$useExternalDb) {
    $sha = [System.Security.Cryptography.SHA256]::Create()
    $hashBytes = $sha.ComputeHash([System.Text.Encoding]::UTF8.GetBytes($data.ToLowerInvariant()))
    $hash8 = -join ($hashBytes[0..3] | ForEach-Object { $_.ToString('x2') })
    $aliasPath = Join-Path $env:TEMP "watchdog-mysql-$hash8"
    if (!(Test-Path -LiteralPath $aliasPath)) {
        New-Item -ItemType Junction -Path $aliasPath -Target $data | Out-Null
    }
    $link = Get-Item -LiteralPath $aliasPath -Force
    if ($link.LinkType -ne 'Junction' -or @($link.Target)[0] -ne $data) {
        throw "MySQL 数据目录链接异常：$aliasPath"
    }

    $dbRoot = Read-OrCreateCredential 'minimal-db-root' 'root'
    $dbReader = Read-OrCreateCredential 'minimal-db-reader' 'watchdog_reader'
    if (!(Test-Path -LiteralPath (Join-Path $data 'mysql.ibd'))) {
        if (Get-ChildItem -LiteralPath $data -Force | Select-Object -First 1) {
            throw '四表数据目录中已有残留文件，请查看 logs\minimal-db-init.stderr.log'
        }
        $init = Start-Process -FilePath $mysqlD -ArgumentList ('--no-defaults --initialize-insecure --datadir="{0}" --console' -f $aliasPath) `
            -PassThru -Wait -WindowStyle Hidden -RedirectStandardOutput (Join-Path $logs 'minimal-db-init.stdout.log') `
            -RedirectStandardError (Join-Path $logs 'minimal-db-init.stderr.log')
        if ($init.ExitCode -ne 0) { throw 'MySQL 初始化失败，请查看 logs\minimal-db-init.stderr.log' }
    }

    $databaseProcess = Find-OwnedProcess 'minimal-db'
    if (!$databaseProcess) {
        $arguments = '--no-defaults --datadir="{0}" --port={1} --bind-address=127.0.0.1 --mysqlx=OFF --skip-log-bin --console' -f $aliasPath,$dbPort
        $databaseProcess = Start-ServiceProcess 'minimal-db' $mysqlD $arguments $dbPort
    }

    $database = 'watchdog_monitor'
    $ready = $false
    for ($i=0; $i -lt 45; $i++) {
        if ($databaseProcess.HasExited) { throw 'MySQL 已退出，请查看 logs\minimal-db.stderr.log' }
        if ((Invoke-MonitorSql $dbRoot 'SELECT 1;' -Quiet) -eq '1') { $ready = $true; break }
        if ((Invoke-MonitorSql $dbRoot 'SELECT 1;' -InitialRoot -Quiet) -eq '1') {
            $rootPassword = $dbRoot.GetNetworkCredential().Password
            Invoke-MonitorSql $dbRoot "ALTER USER 'root'@'localhost' IDENTIFIED BY '$rootPassword';" -InitialRoot | Out-Null
            $ready = $true
            break
        }
        Start-Sleep -Milliseconds 500
    }
    if (!$ready) { throw '四表 MySQL 未就绪，请查看 logs\minimal-db.stderr.log' }

    $readerPassword = $dbReader.GetNetworkCredential().Password
    $instanceSql = @"
CREATE DATABASE IF NOT EXISTS watchdog_monitor CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;
CREATE USER IF NOT EXISTS 'watchdog_reader'@'localhost' IDENTIFIED BY '$readerPassword';
GRANT SELECT ON watchdog_monitor.* TO 'watchdog_reader'@'localhost';
"@
    Invoke-MonitorSql $dbRoot $instanceSql | Out-Null

    $marker = Join-Path $data '.watchdog-import-complete'
    if (!(Test-Path -LiteralPath $marker)) {
        $tableCount = Invoke-MonitorSql $dbRoot "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = '$database';"
        if ($tableCount -ne '0') { throw '四表库已有数据但初始化未完成，请检查数据库，启动脚本不会覆盖已有记录' }
        foreach ($file in @('schema.sql', 'seed.sql')) {
            Invoke-MonitorSql $dbRoot (Get-Content -LiteralPath (Join-Path $bundle "database\$file") -Raw -Encoding UTF8) $database | Out-Null
        }
        $cameraFile = Join-Path $private 'minimal-camera.local.sql'
        if (Test-Path -LiteralPath $cameraFile) {
            Invoke-MonitorSql $dbRoot (Get-Content -LiteralPath $cameraFile -Raw -Encoding UTF8) $database | Out-Null
        }
        New-Item -ItemType File -Path $marker | Out-Null
    }

    if ($DatabaseOnly) { Write-Output '四表数据库已启动'; exit 0 }
    $effectiveDbUser = $dbReader.UserName
    $effectiveDbPassword = $readerPassword
} else {
    if ($DatabaseOnly) { Write-Output '已指定外部数据库 URL，跳过内置 MySQL 启动'; exit 0 }
    $effectiveDbUser = if ($env:MONITOR_DB_USER) { $env:MONITOR_DB_USER } else { 'root' }
    $effectiveDbPassword = if ($null -ne $env:MONITOR_DB_PASSWORD) { $env:MONITOR_DB_PASSWORD } else { '' }
}

$jar = Join-Path $bundle 'monitor-minimal.jar'
if (!(Test-Path -LiteralPath $jar)) { throw '没有找到 minimal\monitor-minimal.jar' }
$javaProcess = Find-OwnedProcess 'minimal-java'
if (!$javaProcess) {
    $oldUser = $env:MONITOR_DB_USER
    $oldPassword = $env:MONITOR_DB_PASSWORD
    $oldDbUrl = $env:MONITOR_DATABASE_URL
    try {
        $env:MONITOR_DB_USER = $effectiveDbUser
        $env:MONITOR_DB_PASSWORD = $effectiveDbPassword
        if ($useExternalDb) {
            $env:MONITOR_DATABASE_URL = $ExternalDbUrl
        }
        if (!$env:WATCHDOG_FFMPEG) {
            $ffmpeg = Get-Command ffmpeg.exe -ErrorAction SilentlyContinue
            if ($ffmpeg) {
                $target = @((Get-Item -LiteralPath $ffmpeg.Source).Target)[0]
                $env:WATCHDOG_FFMPEG = if ($target) { $target } else { $ffmpeg.Source }
            }
        }
        $javaProcess = Start-ServiceProcess 'minimal-java' $java ('-jar "{0}"' -f $jar) $webPort
    } finally {
        $env:MONITOR_DB_USER = $oldUser
        $env:MONITOR_DB_PASSWORD = $oldPassword
        $env:MONITOR_DATABASE_URL = $oldDbUrl
    }
}
Wait-ForMonitor $javaProcess
$url = "http://127.0.0.1:$webPort/hbgpc/video/"
Write-Output "监控已启动 $url"
if (!$NoBrowser) { Start-Process $url }