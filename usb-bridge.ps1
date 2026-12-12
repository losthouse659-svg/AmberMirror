param(
    [ValidateSet("s24-to-tab", "tab-to-s24")]
    [string]$Direction = "s24-to-tab"
)

$s24 = "RZCY51PN30R"
$tab = "R52WA0JM9TX"

if ($Direction -eq "s24-to-tab") {
    $hostDev = $s24
    $viewDev = $tab
} else {
    $hostDev = $tab
    $viewDev = $s24
}

adb -s $hostDev forward --remove-all 2>$null
adb -s $viewDev reverse --remove-all 2>$null

adb -s $hostDev forward tcp:48720 tcp:48720
adb -s $hostDev forward tcp:48721 tcp:48721
adb -s $viewDev reverse tcp:48720 tcp:48720
adb -s $viewDev reverse tcp:48721 tcp:48721

Write-Host "USB Bridge aktivni ($Direction): Host=$hostDev -> Viewer=$viewDev (127.0.0.1:48720/48721)" -ForegroundColor Green
