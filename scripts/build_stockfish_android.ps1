[CmdletBinding()]
param(
    [string]$StockfishSrcDir = "C:\Users\hamid\Documents\Projects\Tools\ChessScreenAnalyzer\engines\stockfish\stockfish\src",
    [string]$AndroidHome = $env:ANDROID_HOME,
    [string]$NdkBinDir = "",
    [int]$Jobs = [Math]::Max(2, [Environment]::ProcessorCount),
    [switch]$CleanCache
)

$ErrorActionPreference = "Stop"

$RepoRoot = Split-Path -Parent $PSScriptRoot
$EngineDir = Join-Path $RepoRoot "core\engine"
$CacheDir = Join-Path $EngineDir "build\stockfish_cache"
$ObjDir = Join-Path $CacheDir "obj"
$JniLibsDir = Join-Path $EngineDir "src\main\jniLibs\arm64-v8a"
$ReaperSrc = Join-Path $EngineDir "src\main\cpp\sf_reap_wrapper.c"
$OutStockfish = Join-Path $JniLibsDir "libstockfish.so"
$OutReaper = Join-Path $JniLibsDir "libsf_reap_wrapper.so"

if ($CleanCache -and (Test-Path $CacheDir)) {
    Remove-Item -Recurse -Force $CacheDir
}

if (-not (Test-Path $StockfishSrcDir)) {
    throw "Stockfish source directory not found: $StockfishSrcDir"
}
if (-not (Test-Path $ReaperSrc)) {
    throw "Process-reaper source file not found: $ReaperSrc"
}

if ([string]::IsNullOrWhiteSpace($AndroidHome)) {
    $localProperties = Join-Path $RepoRoot "local.properties"
    if (Test-Path $localProperties) {
        $sdkLine = Get-Content $localProperties | Where-Object { $_ -match '^\s*sdk\.dir\s*=' } | Select-Object -First 1
        if ($sdkLine) {
            $rawSdk = ($sdkLine -split '=', 2)[1].Trim()
            $AndroidHome = $rawSdk -replace '\\\\', '\' -replace '\\:', ':'
        }
    }
}
if ([string]::IsNullOrWhiteSpace($AndroidHome)) {
    $AndroidHome = Join-Path $env:LOCALAPPDATA "Android\Sdk"
}

if ([string]::IsNullOrWhiteSpace($NdkBinDir)) {
    $preferredNdk = Join-Path $AndroidHome "ndk\27.2.12479018\toolchains\llvm\prebuilt\windows-x86_64\bin"
    if (Test-Path $preferredNdk) {
        $NdkBinDir = $preferredNdk
    } else {
        $ndkRoot = Join-Path $AndroidHome "ndk"
        if (Test-Path $ndkRoot) {
            $candidates = Get-ChildItem $ndkRoot -Directory | Sort-Object Name -Descending
            foreach ($cand in $candidates) {
                $binCand = Join-Path $cand.FullName "toolchains\llvm\prebuilt\windows-x86_64\bin"
                if (Test-Path $binCand) {
                    $NdkBinDir = $binCand
                    break
                }
            }
        }
    }
}

if ([string]::IsNullOrWhiteSpace($NdkBinDir) -or -not (Test-Path $NdkBinDir)) {
    throw "Android NDK LLVM bin directory not found. Set ANDROID_HOME or pass -NdkBinDir."
}

$Clang = Join-Path $NdkBinDir "aarch64-linux-android29-clang.cmd"
$ClangXX = Join-Path $NdkBinDir "aarch64-linux-android29-clang++.cmd"
$LlvmStrip = Join-Path $NdkBinDir "llvm-strip.exe"
$LlvmReadElf = Join-Path $NdkBinDir "llvm-readelf.exe"

foreach ($tool in @($Clang, $ClangXX, $LlvmStrip, $LlvmReadElf)) {
    if (-not (Test-Path $tool)) {
        throw "Required NDK tool missing: $tool"
    }
}

New-Item -ItemType Directory -Force -Path $CacheDir, $ObjDir, $JniLibsDir | Out-Null

# 1. Resolve EvalFileDefaultName from evaluate.h and download/verify the NNUE network.
$evaluateH = Join-Path $StockfishSrcDir "evaluate.h"
$evalMatch = Select-String -Path $evaluateH -Pattern 'EvalFileDefaultName\s+"(nn-([0-9a-f]{12})\.nnue)"' | Select-Object -First 1
if (-not $evalMatch) {
    throw "Could not parse EvalFileDefaultName from $evaluateH"
}
$NnueFileName = $evalMatch.Matches[0].Groups[1].Value
$NnueExpectedPrefix = $evalMatch.Matches[0].Groups[2].Value.ToLowerInvariant()
$NnueCachePath = Join-Path $CacheDir $NnueFileName

function Test-NnueHash {
    param([string]$Path, [string]$ExpectedPrefix12)
    if (-not (Test-Path $Path)) { return $false }
    $hash = (Get-FileHash -Algorithm SHA256 -Path $Path).Hash.ToLowerInvariant()
    return $hash.StartsWith($ExpectedPrefix12)
}

if (-not (Test-NnueHash -Path $NnueCachePath -ExpectedPrefix12 $NnueExpectedPrefix)) {
    if (Test-Path $NnueCachePath) {
        Remove-Item -Force $NnueCachePath
    }
    $urls = @(
        "https://tests.stockfishchess.org/api/nn/$NnueFileName",
        "https://github.com/official-stockfish/networks/raw/master/$NnueFileName"
    )
    $downloaded = $false
    foreach ($url in $urls) {
        Write-Host "Downloading $NnueFileName from $url ..."
        $tmpFile = "$NnueCachePath.tmp"
        try {
            if (Test-Path $tmpFile) { Remove-Item -Force $tmpFile }
            $curlExe = Get-Command curl.exe -ErrorAction SilentlyContinue
            if ($curlExe) {
                & $curlExe.Source -fSL --silent --show-error --connect-timeout 20 --max-time 300 --retry 2 $url -o $tmpFile
                if ($LASTEXITCODE -ne 0) {
                    throw "curl.exe failed with exit code $LASTEXITCODE"
                }
            } else {
                $wc = New-Object System.Net.WebClient
                try {
                    $wc.DownloadFile($url, $tmpFile)
                } finally {
                    $wc.Dispose()
                }
            }
            if (Test-NnueHash -Path $tmpFile -ExpectedPrefix12 $NnueExpectedPrefix) {
                Move-Item -Force $tmpFile $NnueCachePath
                $downloaded = $true
                break
            } else {
                Write-Warning "SHA-256 verification failed for download from $url"
                Remove-Item -Force $tmpFile -ErrorAction SilentlyContinue
            }
        } catch {
            Write-Warning "Failed downloading from ${url}: $_"
            Remove-Item -Force $tmpFile -ErrorAction SilentlyContinue
        }
    }
    if (-not $downloaded) {
        throw "Failed to download and verify $NnueFileName (expected SHA-256 prefix $NnueExpectedPrefix)"
    }
}
$nnueFullSha = (Get-FileHash -Algorithm SHA256 -Path $NnueCachePath).Hash.ToLowerInvariant()
$nnueBytes = (Get-Item $NnueCachePath).Length
Write-Host "Verified NNUE: $NnueFileName ($nnueBytes bytes, sha256=$nnueFullSha)"

# 2. Compile libsf_reap_wrapper.so (16 KB page aligned PIE executable)
Write-Host "Compiling libsf_reap_wrapper.so ..."
$reaperTmp = Join-Path $CacheDir "libsf_reap_wrapper.so.unstripped"
& $Clang -O2 -Wall -Wextra -Werror -fPIE -pie -fuse-ld=lld "-Wl,-z,max-page-size=16384" $ReaperSrc -o $reaperTmp
if ($LASTEXITCODE -ne 0) {
    throw "Failed to compile sf_reap_wrapper.c (exit code $LASTEXITCODE)"
}
Copy-Item -Force $reaperTmp $OutReaper
& $LlvmStrip --strip-all $OutReaper
if ($LASTEXITCODE -ne 0) {
    throw "Failed to strip $OutReaper"
}

# 3. Compile Stockfish 19 for arm64-v8a (universal armv8-a + NEON, embedded NNUE, 16 KB aligned)
$StockfishSources = @(
    "attacks.cpp",
    "benchmark.cpp",
    "bitboard.cpp",
    "evaluate.cpp",
    "main.cpp",
    "misc.cpp",
    "movegen.cpp",
    "movepick.cpp",
    "position.cpp",
    "search.cpp",
    "thread.cpp",
    "timeman.cpp",
    "tt.cpp",
    "uci.cpp",
    "ucioption.cpp",
    "tune.cpp",
    "syzygy/tbprobe.cpp",
    "nnue/nnue_accumulator.cpp",
    "nnue/nnue_misc.cpp",
    "nnue/network.cpp",
    "nnue/features/half_ka_v2_hm.cpp",
    "nnue/features/full_threats.cpp",
    "nnue/features/pp_3wide.cpp",
    "engine.cpp",
    "score.cpp",
    "memory.cpp"
)

$CxxFlags = @(
    "-march=armv8-a",
    "-O3",
    "-funroll-loops",
    "-DNDEBUG",
    "-DIS_64BIT",
    "-DUSE_POPCNT",
    "-DUSE_NEON=8",
    "-DARCH=armv8-universal",
    "-fPIE",
    "-stdlib=libc++",
    "-std=c++17",
    "-fno-exceptions",
    "-Wall",
    "-Wcast-qual",
    "-Wno-deprecated-declarations",
    "-I$StockfishSrcDir",
    "-I$CacheDir"
)

Write-Host "Compiling Stockfish 19 ($($StockfishSources.Count) translation units, Jobs=$Jobs) ..."
$CompileTasks = @()
foreach ($relSrc in $StockfishSources) {
    $srcPath = Join-Path $StockfishSrcDir ($relSrc -replace '/', '\')
    if (-not (Test-Path $srcPath)) {
        throw "Missing Stockfish source file: $srcPath"
    }
    $objName = ($relSrc -replace '[/\\]', '_') + ".o"
    $objPath = Join-Path $ObjDir $objName
    $CompileTasks += [pscustomobject]@{
        RelSrc  = $relSrc
        SrcPath = $srcPath
        ObjPath = $objPath
    }
}

# Parallel compilation using PowerShell background jobs / runspaces
$maxParallel = [Math]::Max(1, [Math]::Min($Jobs, $CompileTasks.Count))
$runspacePool = [runspacefactory]::CreateRunspacePool(1, $maxParallel)
$runspacePool.Open()

$scriptBlock = {
    param($ClangXXPath, $Flags, $SrcPath, $ObjPath, $WorkDir)
    Set-Location $WorkDir
    $argsList = @($Flags + @("-c", $SrcPath, "-o", $ObjPath))
    $output = & $ClangXXPath @argsList 2>&1
    [pscustomobject]@{
        ExitCode = $LASTEXITCODE
        SrcPath  = $SrcPath
        ObjPath  = $ObjPath
        Output   = ($output | Out-String)
    }
}

$invocations = @()
foreach ($task in $CompileTasks) {
    $ps = [powershell]::Create().AddScript($scriptBlock)
    [void]$ps.AddArgument($ClangXX)
    [void]$ps.AddArgument($CxxFlags)
    [void]$ps.AddArgument($task.SrcPath)
    [void]$ps.AddArgument($task.ObjPath)
    [void]$ps.AddArgument($CacheDir)
    $ps.RunspacePool = $runspacePool
    $invocations += [pscustomobject]@{
        Task       = $task
        PowerShell = $ps
        Handle     = $ps.BeginInvoke()
    }
}

$objFiles = @()
$failed = @()
foreach ($inv in $invocations) {
    $res = $inv.PowerShell.EndInvoke($inv.Handle)
    $inv.PowerShell.Dispose()
    if ($res.ExitCode -ne 0) {
        $failed += $res
    } else {
        Write-Host "  [CC] $($inv.Task.RelSrc)"
        $objFiles += $inv.Task.ObjPath
    }
}
$runspacePool.Close()
$runspacePool.Dispose()

if ($failed.Count -gt 0) {
    foreach ($f in $failed) {
        Write-Error "Compile failed for $($f.SrcPath):`n$($f.Output)"
    }
    throw "Stockfish compilation failed ($($failed.Count) files)."
}

Write-Host "Linking libstockfish.so ..."
$sfTmp = Join-Path $CacheDir "libstockfish.so.unstripped"
$LdFlags = @(
    "-fPIE",
    "-pie",
    "-static-libstdc++",
    "-fuse-ld=lld",
    "-Wl,-z,max-page-size=16384",
    "-pthread"
)
& $ClangXX @objFiles @LdFlags -o $sfTmp
if ($LASTEXITCODE -ne 0) {
    throw "Failed to link libstockfish.so (exit code $LASTEXITCODE)"
}

Copy-Item -Force $sfTmp $OutStockfish
& $LlvmStrip --strip-all $OutStockfish
if ($LASTEXITCODE -ne 0) {
    throw "Failed to strip $OutStockfish"
}

# 4. Verify 16 KB ELF PT_LOAD alignment on both output binaries
function Assert-16KbAligned {
    param([string]$BinaryPath)
    $readelfOut = & $LlvmReadElf -l $BinaryPath
    if ($LASTEXITCODE -ne 0) {
        throw "llvm-readelf failed on $BinaryPath"
    }
    $loadLines = $readelfOut | Where-Object { $_ -match '^\s*LOAD\s+' }
    if (-not $loadLines -or $loadLines.Count -eq 0) {
        throw "No PT_LOAD segments found in $BinaryPath"
    }
    foreach ($line in $loadLines) {
        if ($line -notmatch '\s0x4000\s*$') {
            throw "PT_LOAD segment is NOT 16 KB (0x4000) aligned in ${BinaryPath}: $line"
        }
    }
    Write-Host "Verified 16 KB PT_LOAD alignment ($($loadLines.Count) segments): $BinaryPath"
}

Assert-16KbAligned -BinaryPath $OutReaper
Assert-16KbAligned -BinaryPath $OutStockfish

$reaperSize = (Get-Item $OutReaper).Length
$sfSize = (Get-Item $OutStockfish).Length
Write-Host ""
Write-Host "Build complete:"
Write-Host "  $OutReaper ($reaperSize bytes)"
Write-Host "  $OutStockfish ($sfSize bytes)"
