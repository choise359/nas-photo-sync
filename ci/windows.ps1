# Проверка установленной программы: обновление, автозагрузка, перетаскивание, защита кода
Add-Type -AssemblyName System.Windows.Forms, System.Drawing
Add-Type @'
using System; using System.Runtime.InteropServices;
public class W { [DllImport("user32.dll")] public static extern bool SetWindowPos(IntPtr h, IntPtr a, int x, int y, int cx, int cy, uint f);
[DllImport("user32.dll")] public static extern bool SetForegroundWindow(IntPtr h); }
'@
New-Item -ItemType Directory -Force shots | Out-Null
function Shot($n) { $b=[System.Windows.Forms.SystemInformation]::VirtualScreen; $i=New-Object Drawing.Bitmap $b.Width,$b.Height; $g=[Drawing.Graphics]::FromImage($i); $g.CopyFromScreen(0,0,0,0,$i.Size); $i.Save("$pwd\shots\$n.png") }
function Code($c) { (curl.exe -s -o NUL -w "%{http_code}" -H "X-Token: $c" http://127.0.0.1:8766/check) }
$app = "$env:LOCALAPPDATA\SyncFile\SyncFile.exe"
Start-Process out\old.exe -ArgumentList "/passive" -Wait
"installed: $(Test-Path $app)"; if (!(Test-Path $app)) { Get-ChildItem $env:LOCALAPPDATA | Select Name; exit 1 }
Start-Process $app; Start-Sleep 15; Shot "1-old"
$n0=(Get-Process SyncFile).Count
Start-Process $app; Start-Sleep 6; "processes before/after second start: $n0 / $((Get-Process SyncFile).Count)"
Get-Process SyncFile | Stop-Process -Force
$env:SF_TEST_SETUP="$pwd\out\SyncFile-Windows.exe"; $env:SF_TEST_APP=$app
.\gradlew.bat --no-daemon -p desktop test --rerun --tests "*installUpdate*" | Select-Object -Last 4
$env:SF_TEST_SETUP=$null
$ok=$false; foreach ($i in 1..40) { Start-Sleep 3; if (Get-Process SyncFile -ErrorAction SilentlyContinue) { $ok=$true; break } }
"restarted after update: $ok"; Start-Sleep 15
"version in cfg: $(Select-String -Path "$env:LOCALAPPDATA\SyncFile\app\SyncFile.cfg" -Pattern 'syncfile.version')"
$h=(Get-Process SyncFile | ? { $_.MainWindowHandle -ne 0 } | Select -First 1).MainWindowHandle
[W]::SetWindowPos($h,[IntPtr]::Zero,0,0,1000,720,0x40) | Out-Null; [W]::SetForegroundWindow($h) | Out-Null
Start-Sleep 2; Shot "2-new"
Set-Content "$env:TEMP\drag me, ok.txt" "hello"
[W]::SetWindowPos($h,[IntPtr]::Zero,20,0,1000,720,0) | Out-Null
java ci\Drag.java "$env:TEMP\drag me, ok.txt" 750 300 "$pwd\shots\3-dragging.png"; Shot "4-dropped"
$set="$env:APPDATA\SyncFile\settings.json"; $c=(Get-Content $set | ConvertFrom-Json).code
"code format ok: $($c -cmatch '^[a-z0-9]{6}$')"
curl.exe -s -X PUT -H "X-Token: $c" -H "X-Name: photo%2C1.txt" -H "X-Device: Test" --data-binary "@$env:TEMP\drag me, ok.txt" http://127.0.0.1:8766/upload; ""
Start-Sleep 2; Shot "5-received"
java ci\Click.java 814 679; Start-Sleep 4; "autostart on: $((Get-ItemProperty HKCU:\Software\Microsoft\Windows\CurrentVersion\Run).SyncFile)"; Shot "5a-autostart"
java ci\Click.java 814 679; Start-Sleep 4; "autostart off: [$((Get-ItemProperty HKCU:\Software\Microsoft\Windows\CurrentVersion\Run).SyncFile)]"
java ci\Click.java 470 627; Start-Sleep 6; (New-Object -ComObject Shell.Application).Windows() | % { $_.Quit() }; Start-Sleep 2
java ci\Click.java 470 627; Start-Sleep 6; Shot "5b-showfile"
(New-Object -ComObject Shell.Application).Windows() | % { "explorer: $($_.LocationURL) selected: $($_.Document.SelectedItems() | % Name)"; $_.Quit() }; Start-Sleep 1
java ci\Click.java 460 139; Start-Sleep 4; "switched off: $(Code $c)"; java ci\Click.java 460 139; Start-Sleep 4; "switched on: $(Code $c)"
"codes: $(Code aaaaaa) $(Code bbbbbb) $(Code cccccc)"; Start-Sleep 3; Shot "6-blocked"
Start-Sleep 4; "after block: $(Code $c)"
$s=Get-Content $set | ConvertFrom-Json; "enabled=$($s.receive) from=$($s.alertFrom) codeChanged=$($s.code -ne $c)"
Get-Process SyncFile | Stop-Process -Force
foreach ($l in 'es','fr','it','zh','en') { $s | Add-Member -Force lang $l; $s.receive=$true; [IO.File]::WriteAllText($set,($s | ConvertTo-Json -Depth 5)); Start-Process $app; Start-Sleep 8; Shot "7-$l"; Get-Process SyncFile | Stop-Process -Force; Start-Sleep 1 }
$s.lang="ru"; [IO.File]::WriteAllText($set,($s | ConvertTo-Json -Depth 5)); Start-Process $app -ArgumentList "--tray"; Start-Sleep 8; Shot "8-tray"; "tray running: $([bool](Get-Process SyncFile -ErrorAction SilentlyContinue)), windows: $((Get-Process SyncFile | ? { $_.MainWindowHandle -ne 0 }).Count)"
exit 0
