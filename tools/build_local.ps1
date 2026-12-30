param(
    [string]$VersionCode = "10",
    [string]$VersionName = "1.1.4",
    [Parameter(Mandatory = $true)][string]$FinalName
)
$ksPass = $env:DECIBEL_KS_PASSWORD
if (-not $ksPass) { throw "set DECIBEL_KS_PASSWORD (keystore password) before signing" }
$ksAlias = if ($env:DECIBEL_KS_ALIAS) { $env:DECIBEL_KS_ALIAS } else { "decibel" }
$ErrorActionPreference = "Continue"
$root = "D:\workbuddy\2026-12-23-01-44-36\DecibelMeter"
$sdk  = "C:\Users\juyg2\AppData\Local\Android\Sdk"
$bt   = "$sdk\build-tools\35.0.0"
$jar  = "$sdk\platforms\android-35\android.jar"
$javac = "C:\Program Files\Java\jdk-21.0.10\bin\javac.exe"
$jarTool = "C:\Program Files\Java\jdk-21.0.10\bin\jar.exe"
$out  = "$root\build_manual"
$final = Join-Path (Split-Path $root -Parent) $FinalName

& "$bt\aapt2.exe" compile --dir "$root\app\src\main\res" -o "$out\res.zip"
if ($LASTEXITCODE -ne 0) { throw "aapt2 compile failed" }

& "$bt\aapt2.exe" link -o "$out\linked.apk" -I $jar --manifest "$root\app\src\main\AndroidManifest.xml" --java "$out\gen" --min-sdk-version 26 --target-sdk-version 33 --version-code $VersionCode --version-name $VersionName --auto-add-overlay "$out\res.zip"
if ($LASTEXITCODE -ne 0) { throw "aapt2 link failed" }

$srcDir = "$root\app\src\main\java\com\redmi\decibelmeter"
$srcs = @("$out\gen\com\redmi\decibelmeter\R.java") + (Get-ChildItem $srcDir -Filter *.java | ForEach-Object FullName)
& $javac -encoding UTF-8 -source 17 -target 17 -Xlint:-options -cp $jar -d "$out\classes" @srcs 2>&1 | Where-Object { $_ -match "error" }
if ($LASTEXITCODE -ne 0) { throw "javac failed" }

$cf = (Get-ChildItem "$out\classes" -Recurse -Filter *.class | ForEach-Object FullName)
$argList = @("--lib", $jar, "--min-api", "26", "--output", "$out\dex") + $cf
$argList | Set-Content "$out\d8_args.txt" -Encoding ASCII
& "$bt\d8.bat" "@$out\d8_args.txt" 2>&1 | Where-Object { $_ -match "error" }
if ($LASTEXITCODE -ne 0) { throw "d8 failed" }

& $jarTool uf "$out\linked.apk" -C "$out\dex" classes.dex
if ($LASTEXITCODE -ne 0) { throw "jar update failed" }

& "$bt\zipalign.exe" -p -f 4 "$out\linked.apk" "$out\aligned.apk"
if ($LASTEXITCODE -ne 0) { throw "zipalign failed" }

& "$bt\apksigner.bat" sign --ks "$root\keystore\decibel.jks" --ks-key-alias $ksAlias --ks-pass "pass:$ksPass" --key-pass "pass:$ksPass" --v2-signing-enabled true --out $final "$out\aligned.apk"
if ($LASTEXITCODE -ne 0) { throw "apksigner sign failed" }

$v = & "$bt\apksigner.bat" verify --verbose $final 2>&1
$v | Where-Object { $_ -match "Verifies|Verified using v2" }
Get-Item -LiteralPath $final | Select-Object Name, Length
