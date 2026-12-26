# Windows equivalent of fetch-llama.sh.
# Fetches the pinned llama.cpp sources into app\src\main\cpp\llama.cpp so the
# native build produces the REAL on-device engine instead of the stub.
$ErrorActionPreference = "Stop"

$Tag = if ($env:LLAMA_TAG) { $env:LLAMA_TAG } else { "b13723" }
$Root = Split-Path -Parent $PSScriptRoot
$Dest = Join-Path $Root "app\src\main\cpp\llama.cpp"

if (Test-Path (Join-Path $Dest "CMakeLists.txt")) {
    Write-Host "llama.cpp already present at $Dest (skipping)."
    exit 0
}

Write-Host "Cloning llama.cpp @$Tag into $Dest ..."
if (Test-Path $Dest) { Remove-Item -Recurse -Force $Dest }
git clone --depth 1 --branch $Tag https://github.com/ggml-org/llama.cpp $Dest
if ($LASTEXITCODE -ne 0) { throw "git clone failed" }
Remove-Item -Recurse -Force (Join-Path $Dest ".git")

Write-Host "Done. Open the project in Android Studio or run: .\gradlew.bat :app:assembleDebug"
