$ErrorActionPreference = 'Stop'
$csc = 'C:\Windows\Microsoft.NET\Framework64\v4.0.30319\csc.exe'
$outDir = Join-Path $PSScriptRoot 'dist'
New-Item -ItemType Directory -Force -Path $outDir | Out-Null
$outExe = Join-Path $outDir 'LuminaModels-Installer.exe'

$argsList = @(
    '/nologo',
    '/target:winexe',
    '/optimize+',
    '/platform:anycpu',
    "/win32manifest:$PSScriptRoot\app.manifest",
    "/out:$outExe",
    '/r:System.dll',
    '/r:System.Core.dll',
    '/r:System.Drawing.dll',
    '/r:System.Windows.Forms.dll',
    '/r:System.Net.Http.dll',
    '/r:System.Web.Extensions.dll',
    '/r:System.Management.dll',
    '/r:System.IO.Compression.dll',
    '/r:System.IO.Compression.FileSystem.dll',
    "$PSScriptRoot\Models.cs",
    "$PSScriptRoot\InstanceSniffer.cs",
    "$PSScriptRoot\ModSyncService.cs",
    "$PSScriptRoot\MainForm.cs",
    "$PSScriptRoot\Program.cs"
)

& $csc @argsList
if ($LASTEXITCODE -ne 0) { throw "csc failed with exit code $LASTEXITCODE" }
Get-Item $outExe | Select-Object Name, Length, LastWriteTime
