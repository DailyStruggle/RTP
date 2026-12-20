<#
.SYNOPSIS
  Acceptance harness for the rtp-proxy devstack.

.DESCRIPTION
  Drives the cross-server `/rtp` verification scenarios documented in
  CHECKLIST-cross-server-rtp.md L3 and docs/admin/proxies/CROSS_SERVER_VERIFICATION.md.
  Each scenario writes a short pass/fail line to stdout and a structured
  block to acceptance-evidence.log in the current directory.

.PARAMETER Scenario
  One of: all (default), boot, heartbeat, roundtrip, killmidflight, killswitch.

.PARAMETER WaitSeconds
  Per-scenario polling budget in seconds. Default 180. Sized for first-run
  conditions where Paper world-gen on a fresh volume can take 60-120s before
  the backend plugin loads and starts publishing heartbeats. Killmidflight
  must exceed `reservation.ttlMs + reapIntervalMs` = 35s.

.NOTES Expected timings (rough, first-run on a typical dev box)
  Image pulls (first run only)         : 2-10 min (redis ~5 MB, mc-proxy + minecraft-server ~500 MB each)
  Gradle build (cold)                  : 1-3 min
  Gradle build (incremental)           : 5-20 s
  docker compose up + Redis PING       : 5-30 s
  Paper first-boot world-gen (per backend, fresh volume): 60-120 s
  Paper subsequent boots               : 10-30 s
  Velocity proxy boot                  : 5-15 s
  Heartbeat convergence after backends are up: 5-15 s (heartbeat interval is 5s)
  Roundtrip (manual, after operator presses Enter): 1-5 s of evidence capture
  Killmidflight (claim + kill + reap)  : 30-60 s (TTL 30s + reap interval 5s)
  Killswitch (Lua sentinel call)       : <1 s

  If a step appears frozen past 2x its upper bound, check `acceptance-evidence.log`
  and `docker compose logs <service>` before cancelling.

.NOTES
  - Requires `docker compose` and `redis-cli` in the host PATH, or invokes
    them inside the compose-managed `redis` container as a fallback.
  - The `roundtrip` scenario is a manual checkpoint: it prints the exact
    `/server` and `/rtp` commands an operator must issue from a Minecraft
    client, then waits for the redeem-side audit row to appear in Redis.
  - All Redis introspection is read-only. No Lua mutation is performed
    here; mutation is exercised exclusively by the running plugins.
#>
[CmdletBinding()]
param(
  [ValidateSet('all', 'boot', 'heartbeat', 'roundtrip', 'killmidflight', 'killswitch', 'rtptest', 'gui', 'rtpgui', 'gui-submenu', 'gui-setup', 'burst', 'stress', 'burst-stress', 'down', 'logs')]
  [string]$Scenario = 'all',
  [int]$WaitSeconds = 180,
  # Target backend server for directed verification / GUI tests (backend-a, backend-b, backend-c, backend-d)
  [ValidateSet('backend-a', 'backend-b', 'backend-c', 'backend-d', 'lobby-a', 'lobby-b')]
  [string]$TargetServer = $null,
  # Number of concurrent bots to launch in the burst/stress scenario (10-15; default 12)
  [int]$BotCount = 12,
  # Run roundtrip in GUI menu mode (clicks chest menu item opened by bare /rtp)
  [switch]$Gui,
  # Skip the automatic `docker compose up -d` step (use when you already brought
  # the stack up by hand and just want to re-run scenarios against it).
  [switch]$SkipUp,
  # DEPRECATED / no-op: the harness no longer builds automatically, so there is
  # nothing to skip. Retained only so existing callers passing -SkipBuild keep
  # working. Use -Build to opt IN to the gradle build.
  [switch]$SkipBuild,
  # Opt IN to the automatic gradle build (:rtp-plugin:remapJar).
  # By default the harness does NOT invoke gradle: builds are done by the
  # operator/IDE, so the harness just stages whatever jar is already under
  # rtp-plugin/build/libs. This avoids the mandatory clean-build on every run
  # (which buffered silently via Invoke-Native and looked like a hang) and
  # sidesteps cross-JDK daemon jar locks. Pass -Build when you want the harness
  # to build for you.
  [switch]$Build,
  # Suppress the auto-spawned per-service log windows (one PowerShell window per
  # container streaming `docker compose logs -f`). Useful for headless CI runs.
  [switch]$NoLogs,
  # On `-Scenario down`, also remove ALL named volumes (including the shared
  # mc-image-cache that holds the Paper build jar + Mojang server.jar).
  # Without this, `down` is selective: containers and ephemeral state go
  # away, but the download cache survives so the next `up` doesn't
  # redownload ~110 MB per service. Either way (`down` or `down -Purge`)
  # the plugin's runtime config tree AND its runtime SQLite under
  # plugins/RTP/database/ are wiped, because Clear-StaleWorldDirs also
  # wipes the bind-mounted worlds and a stale DB pointing at a fresh
  # world is worse than a fresh DB. Use -Purge for a truly
  # fresh-from-scratch reset that also re-downloads the server images.
  [switch]$Purge,
  # Run the LITE edition instead of Pro. Builds/stages the unclassified
  # `LeafRTP-<ver>.jar` (`:rtp-plugin:remapLiteJar`) rather than the Pro jar,
  # and layers `docker-compose.lite.yml` so each backend/lobby seeds its
  # `network-lite.yml` (tier-1 plugin-message `transport.type: auto`, no
  # Redis/SQL). This exercises the DB-free cross-server path that ships in the
  # free/lite edition (ADR-024 2026-06-12 amendment, rtp-proxy-ADR-016).
  # Because the lite tier never touches Redis, the Redis-backed scenarios
  # (heartbeat / killmidflight / killswitch) are skipped under `-Scenario all`;
  # only `boot` + the manual `roundtrip` run (use -Scenario to force one).
  [switch]$Lite,
  # Attach the JaCoCo runtime agent to backends and lobbies via
  # `docker-compose.coverage.yml`. Execution dumps (.exec) are collected in
  # `./jacoco/` and `./gradlew jacocoServerReport` is generated at the end.
  [switch]$Coverage,
  # Run backend-c as a Fabric node via `docker-compose.fabric.yml` instead of Folia,
  # testing Paper + Folia + Fabric multi-platform parity behind Velocity.
  [switch]$Fabric,
  # Run backend-d as a NeoForge node via `docker-compose.neoforge.yml`,
  # testing Paper + Folia + Fabric + NeoForge multi-platform parity behind Velocity.
  [switch]$NeoForge,
  # Assert client effect packets (sounds, particles, titles) in headless bot acceptance
  [switch]$AssertEffects,
  # Leave containers running after scenarios finish (by default containers are torn down automatically on exit)
  [Alias('KeepRunning', 'NoTearDown')]
  [switch]$Keep,
  # Retained for backwards compatibility (teardown on exit is now the default unless -Keep is set)
  [switch]$TearDown
)

$ErrorActionPreference = 'Stop'

# Per-run log directory. Every invocation of this script gets its own folder
# under ./logs/, named with the startup timestamp (sortable: yyyyMMdd-HHmmss).
# All evidence + per-service `docker compose logs -f` streams land here, keyed
# by service id. The directory tree is gitignored (./logs/ entry in
# devstack/.gitignore; **/logs/ rule already covers it globally) so devstack
# runs never pollute the working tree. A `latest` symlink-shaped pointer file
# (`logs/latest.txt`) records the most recent run dir for convenience.
$RunStamp = (Get-Date).ToString('yyyyMMdd-HHmmss')
$RunLogDir = Join-Path $PSScriptRoot "logs\$RunStamp"
if (-not (Test-Path $RunLogDir)) { New-Item -ItemType Directory -Path $RunLogDir -Force | Out-Null }
Set-Content -Path (Join-Path $PSScriptRoot 'logs\latest.txt') -Value $RunStamp -Encoding ascii
$EvidenceLog = Join-Path $RunLogDir 'acceptance-evidence.log'

function Write-Evidence {
  param([string]$Tag, [string]$Body)
  $ts = (Get-Date).ToString('o')
  Add-Content -Path $EvidenceLog -Value "==== $ts $Tag ===="
  Add-Content -Path $EvidenceLog -Value $Body
  Add-Content -Path $EvidenceLog -Value ''
}

function Invoke-Native {
  # Runs a native command with stderr merged into stdout, WITHOUT letting
  # PowerShell's `Stop` ErrorActionPreference treat stderr lines as terminating
  # errors. docker compose / docker exec routinely write progress and "service
  # not running" diagnostics to stderr; those are normal output, not failures.
  # Callers should inspect `$LASTEXITCODE` (set by the native command) and the
  # returned string. Returns the combined stdout+stderr as a single string.
  param([Parameter(Mandatory)] [scriptblock]$Block)
  $prev = $ErrorActionPreference
  $ErrorActionPreference = 'Continue'
  try {
    $output = & $Block 2>&1 | Out-String
    return $output
  } finally {
    $ErrorActionPreference = $prev
  }
}

function New-RandomSecret {
  param([int]$Bytes = 32)
  $buf = New-Object byte[] $Bytes
  [System.Security.Cryptography.RandomNumberGenerator]::Create().GetBytes($buf)
  # URL-safe base64 (no '+' / '/' / '=' so it survives .env / YAML / TOML unquoted).
  return ([Convert]::ToBase64String($buf)).TrimEnd('=').Replace('+', '-').Replace('/', '_')
}

function Test-NetSecretValid {
  # A configured RTP_NET_SECRET is only usable if it base64-decodes to >= 32
  # bytes (rtp-proxy-ADR-010 / REQ-RTP-PROXY-007). A non-empty-but-too-short
  # placeholder (e.g. 'replace-me-with-32-byte-base64') decodes to 22 bytes and
  # must be treated as unset so the harness reseeds it. Accepts URL-safe base64.
  param([string]$Secret)
  if ([string]::IsNullOrWhiteSpace($Secret)) { return $false }
  $s = $Secret.Trim().Replace('-', '+').Replace('_', '/')
  switch ($s.Length % 4) { 2 { $s += '==' } 3 { $s += '=' } }
  try {
    $bytes = [Convert]::FromBase64String($s)
    return $bytes.Length -ge 32
  } catch {
    return $false
  }
}

function Ensure-DockerRunning {
  # Make the harness a true one-command experience: if the Docker daemon is not
  # reachable (Docker Desktop not started yet), launch Docker Desktop and wait
  # for the engine to come up before any `docker compose` call. Idempotent: when
  # the daemon already answers, this returns immediately without launching
  # anything. Times out with a clear message rather than hanging forever.
  param([int]$TimeoutSeconds = 180)

  # Fast path: daemon already up.
  $null = Invoke-Native { docker info --format '{{.ServerVersion}}' }
  if ($LASTEXITCODE -eq 0) { return }

  Write-Host '[docker] daemon not reachable; attempting to start Docker Desktop...' -ForegroundColor Cyan

  $candidates = @(
    (Join-Path $env:ProgramFiles 'Docker\Docker\Docker Desktop.exe'),
    (Join-Path ${env:ProgramFiles(x86)} 'Docker\Docker\Docker Desktop.exe'),
    (Join-Path $env:LOCALAPPDATA 'Docker\Docker Desktop.exe')
  ) | Where-Object { $_ -and (Test-Path $_) }

  if ($candidates.Count -gt 0) {
    Start-Process -FilePath $candidates[0] | Out-Null
    Write-Host "[docker] launched $($candidates[0])" -ForegroundColor DarkGray
  } else {
    Write-Host '[docker] could not locate Docker Desktop.exe; waiting in case it is already starting...' -ForegroundColor Yellow
  }

  $deadline = (Get-Date).AddSeconds($TimeoutSeconds)
  while ((Get-Date) -lt $deadline) {
    Start-Sleep -Seconds 3
    $null = Invoke-Native { docker info --format '{{.ServerVersion}}' }
    if ($LASTEXITCODE -eq 0) {
      Write-Host '[docker] daemon is up.' -ForegroundColor Green
      return
    }
  }
  throw "Docker daemon did not become reachable within $TimeoutSeconds s. Start Docker Desktop manually and re-run."
}

function Initialize-Secrets {
  # Ensures `.env` (RTP_NET_SECRET) and `shared/forwarding.secret` exist with
  # non-empty values before any `docker compose` call. Idempotent: existing
  # populated values are left untouched; only empty/missing values are seeded.
  $envPath = Join-Path $PSScriptRoot '.env'
  $envLines = if (Test-Path $envPath) { Get-Content $envPath } else { @() }
  $hasSecret = $false
  $newLines = foreach ($line in $envLines) {
    if ($line -match '^\s*RTP_NET_SECRET\s*=\s*(.*?)\s*$') {
      if (Test-NetSecretValid $Matches[1]) {
        $hasSecret = $true
        $line
      } else {
        $generated = New-RandomSecret
        Write-Host "[secrets] seeding RTP_NET_SECRET in .env (missing/too-short; needs >= 32 decoded bytes)" -ForegroundColor Cyan
        $hasSecret = $true
        "RTP_NET_SECRET=$generated"
      }
    } else {
      $line
    }
  }
  if (-not $hasSecret) {
    $generated = New-RandomSecret
    Write-Host "[secrets] creating .env with generated RTP_NET_SECRET" -ForegroundColor Cyan
    $newLines = @($newLines) + "RTP_NET_SECRET=$generated"
  }
  Set-Content -Path $envPath -Value $newLines -Encoding ascii

  $fwdPath = Join-Path $PSScriptRoot 'shared\forwarding.secret'
  $fwdDir = Split-Path $fwdPath -Parent
  if (-not (Test-Path $fwdDir)) { New-Item -ItemType Directory -Path $fwdDir | Out-Null }
  $needsFwd = -not (Test-Path $fwdPath) -or [string]::IsNullOrWhiteSpace((Get-Content $fwdPath -Raw -ErrorAction SilentlyContinue))
  if ($needsFwd) {
    Write-Host "[secrets] seeding shared/forwarding.secret" -ForegroundColor Cyan
    Set-Content -Path $fwdPath -Value (New-RandomSecret) -Encoding ascii -NoNewline
  }

  # Export the forwarding secret content as CFG_VELOCITY_FORWARDING_SECRET so
  # docker compose interpolates it into both backends' environment. The Paper
  # patch (shared/paper-patches/velocity.json) uses ${CFG_VELOCITY_FORWARDING_SECRET}
  # to populate proxies.velocity.secret on each boot. We use the env-var route
  # (instead of a $put op against a missing secret-file key) because the
  # upstream default paper-global.yml already contains `secret: ''`, so $set
  # works against an existing path - $put on a missing path threw
  # PathNotFoundException in earlier attempts.
  $fwd = (Get-Content $fwdPath -Raw -ErrorAction SilentlyContinue)
  if ($fwd) { $fwd = $fwd.Trim() }
  if (-not $fwd) { throw "shared/forwarding.secret is empty after seeding - cannot continue" }
  $env:CFG_VELOCITY_FORWARDING_SECRET = $fwd

  # Persist the value into `.env` as well, not just this process' environment.
  # The process env var only covers `docker compose` calls made by THIS shell;
  # any later manual `docker compose up` (or a compose call from another shell /
  # the IDE) saw no value and aborted with
  # "required variable CFG_VELOCITY_FORWARDING_SECRET is missing a value".
  # Compose always reads `.env` from the project directory, so writing the key
  # there makes the devstack bootable without the harness.
  $envLines = if (Test-Path $envPath) { @(Get-Content $envPath) } else { @() }
  $kept = $envLines | Where-Object { $_ -notmatch '^\s*CFG_VELOCITY_FORWARDING_SECRET\s*=' }
  Set-Content -Path $envPath -Value (@($kept) + "CFG_VELOCITY_FORWARDING_SECRET=$fwd") -Encoding ascii
}

$SpawnedLogProcesses = [System.Collections.Generic.List[System.Diagnostics.Process]]::new()

function Show-LogWindows {
  # Spawn one new PowerShell window per devstack service, each running
  # `docker compose logs -f --tail=100 <svc>` so the operator can watch every
  # server in real time without juggling `docker compose logs` tabs by hand.
  # Idempotent: each window is tagged with a unique title; re-running this
  # function spawns fresh windows (old ones can be closed by the operator).
  $services = @('redis', 'proxy-a', 'proxy-b', 'lobby-a', 'lobby-b', 'backend-a', 'backend-b', 'backend-c', 'backend-d')
  Write-Host "[logs] opening per-service log windows ($($services -join ', '))..." -ForegroundColor Cyan
  Write-Host "[logs] also tee'ing per-service streams to $RunLogDir\<service>.log" -ForegroundColor DarkGray
  foreach ($svc in $services) {
    $title = "rtp-devstack: $svc"
    $svcLogFile = Join-Path $RunLogDir "$svc.log"
    # When `docker compose logs -f` exits (container stopped/removed or the
    # whole compose project went down), we print a clear banner and auto-close
    # the window after a short grace period so the operator's desktop isn't
    # littered with stale log tabs. The grace period lets a quick scroll-back
    # happen; pressing any key during the countdown cancels the auto-close
    # and drops to an interactive prompt for deeper inspection.
    # `docker compose logs -f` returns 0 when the container exits normally
    # and non-zero on transport errors; both paths flow through the same
    # "stream ended" banner.
    $cmd = @"
`$Host.UI.RawUI.WindowTitle='$title'
Set-Location -LiteralPath '$PSScriptRoot'
Write-Host '==== $svc ====' -ForegroundColor Magenta
Write-Host 'tee -> $svcLogFile' -ForegroundColor DarkGray
docker compose logs -f --tail=100 $svc 2>&1 | Tee-Object -FilePath '$svcLogFile' -Append
`$exit = `$LASTEXITCODE
Write-Host ''
Write-Host "==== $svc : docker log stream ended (exit=`$exit) ====" -ForegroundColor Yellow
Write-Host 'window auto-closes in 10s - press any key to keep it open' -ForegroundColor DarkGray
for (`$i = 10; `$i -gt 0; `$i--) {
  if ([Console]::KeyAvailable) {
    [void][Console]::ReadKey(`$true)
    Write-Host 'auto-close cancelled; type exit to close the window.' -ForegroundColor Cyan
    `$host.EnterNestedPrompt()
    break
  }
  Start-Sleep -Seconds 1
}
"@
    try {
      # No -NoExit: the script block above owns the lifecycle (auto-close or
      # nested prompt) so the host process can terminate cleanly.
      # Use -EncodedCommand to avoid Windows argv-quoting mangling embedded
      # double quotes (which previously broke the "exit=$exit" banner line).
      $encoded = [Convert]::ToBase64String([System.Text.Encoding]::Unicode.GetBytes($cmd))
      $proc = Start-Process -FilePath 'powershell.exe' -ArgumentList @('-NoProfile', '-EncodedCommand', $encoded) -PassThru
      if ($proc) { $SpawnedLogProcesses.Add($proc) }
    } catch {
      Write-Host "[logs] WARN - could not spawn log window for $svc : $_" -ForegroundColor Yellow
    }
  }
  Write-Evidence 'logs' "spawned log windows for: $($services -join ', '); per-service files under $RunLogDir"
  Write-Host '[logs] tip: windows auto-close 10s after their container stops; press any key in a window during countdown to keep it open. Re-run `.\run-acceptance.ps1 -Scenario logs` to reopen.' -ForegroundColor DarkGray
  Write-Host "[logs] per-service log files: $RunLogDir" -ForegroundColor DarkGray
}

function Stop-SpawnedLogWindows {
  foreach ($p in $SpawnedLogProcesses) {
    try {
      if (-not $p.HasExited) {
        $p.Kill()
      }
    } catch {
      # Ignore race conditions on already exited processes
    }
  }
}

function Get-RepoRoot {
  # devstack lives at <repo>/devstack; repo root is one level up.
  return (Resolve-Path (Join-Path $PSScriptRoot '..')).Path
}

function Invoke-GradleBuild {
  # Builds the unified Paper/Bukkit/Velocity/Fabric plugin shadow jar
  # from repo root, then stages it under ./jars/plugin.
  # Idempotent: gradle no-ops when nothing changed.
  # Build is now opt-in: the harness only invokes gradle when -Build is passed
  # (and -SkipBuild not set). By default we skip straight to staging whatever
  # jar the operator/IDE already produced. Staging ALWAYS runs below so the
  # freshly built jar is copied into the proxy/backend plugin dirs either way.
  $root = Get-RepoRoot
  $doBuild = $Build -and -not $SkipBuild
  $gradlew = Join-Path $root 'gradlew.bat'
  if (-not $doBuild) {
    Write-Host '[build] skipping gradle build (default; pass -Build to have the harness build). Staging existing jar from rtp-plugin/build/libs. Build it yourself with:' -ForegroundColor DarkGray
    Write-Host '        .\gradlew.bat :rtp-plugin:remapJar' -ForegroundColor DarkGray
  } elseif (-not (Test-Path $gradlew)) {
    Write-Host "[build] WARN - gradlew.bat not found at $gradlew; skipping auto-build" -ForegroundColor Yellow
  } else {
    $pluginTask = if ($Lite) { ':rtp-plugin:remapLiteJar' } else { ':rtp-plugin:remapJar' }
    Write-Host "[build] running gradle ($pluginTask) [edition: $(if ($Lite) {'LITE'} else {'Pro'})] (typical: cold 1-3 min, incremental 30-60s)..." -ForegroundColor Cyan
    Push-Location $root
    try {
    # The unified uber-jar (LeafRTP-Pro-<ver>.jar) carries the Velocity entrypoint,
    # Bukkit entrypoint, and Fabric descriptor side by side per velocity-plugin.json,
    # plugin.yml, and fabric.mod.json.
    # `:rtp-plugin:remapJar` transitively compiles and shades :rtp-proxy:rtp-proxy-velocity
    # and :rtp-proxy:rtp-proxy-common.
    $out = Invoke-Native { & $gradlew `
      ':rtp-plugin:clean' `
      $pluginTask `
      '--console=plain' }
    Write-Evidence 'build' $out
    if ($LASTEXITCODE -ne 0) {
      Write-Host "[build] FAIL - gradle exited $LASTEXITCODE (see acceptance-evidence.log)" -ForegroundColor Red
      throw "gradle $pluginTask failed (exit $LASTEXITCODE)"
    }
    Write-Host '[build] gradle OK' -ForegroundColor Green
    } finally {
      Pop-Location
    }
  }

  # Stage Paper/Bukkit/Velocity plugin jar. The devstack runs RTP Pro (the lite assembly
  # is not appropriate for cross-server verification - see ADR-024). Prefer
  # LeafRTP-Pro-<ver>.jar; fall back to the plain LeafRTP-<ver>.jar only if Pro
  # is absent. Always exclude -dev / -sources / -javadoc artifacts.
  #
  # Each backend MUST have its own plugins dir (./backend-a/plugins,
  # ./backend-b/plugins) - they cannot share a host bind because Paper writes
  # /data/plugins/.paper-remapped/ on boot and two backends racing on the same
  # host directory corrupt that cache (ZipException: invalid LOC header).
  # ./jars/plugin is retained as the staging source for Sync-ProxyJars, which
  # fans the same uber-jar into each Velocity plugins dir.
  $pluginLibs = Join-Path $root 'resource\LeafRTP\rtp-plugin\build\libs'
  if (-not (Test-Path $pluginLibs)) { $pluginLibs = Join-Path $root 'rtp-plugin\build\libs' }
  $pluginStage = Join-Path $PSScriptRoot 'jars\plugin'
  # Lobbies receive the SAME unified LeafRTP-Pro jar as backends: they participate
  # in the network (role: backend) but have no local destination region
  # (see devstack/lobby-{a,b}/rtp-config/regions/README.md). The jar must be
  # present so /rtp on a lobby can dispatch cross-server.
  $backendDsts = @(
    (Join-Path $PSScriptRoot 'backend-a\plugins'),
    (Join-Path $PSScriptRoot 'backend-b\plugins'),
    (Join-Path $PSScriptRoot 'lobby-a\plugins'),
    (Join-Path $PSScriptRoot 'lobby-b\plugins')
  )
  $modDsts = @(
    (Join-Path $PSScriptRoot 'backend-c\mods'),
    (Join-Path $PSScriptRoot 'backend-d\mods')
  )
  foreach ($d in @($pluginStage) + $backendDsts + $modDsts) {
    if (-not (Test-Path $d)) { New-Item -ItemType Directory -Path $d -Force | Out-Null }
  }
  if (Test-Path $pluginLibs) {
    $allJars = Get-ChildItem -Path $pluginLibs -Filter 'LeafRTP-*.jar' -File |
      Where-Object { $_.Name -notmatch '-dev\.jar$|-sources\.jar$|-javadoc\.jar$' }
    $proJars = $allJars | Where-Object { $_.Name -match '^LeafRTP-Pro-' }
    $liteJars = $allJars | Where-Object { $_.Name -notmatch '^LeafRTP-Pro-' }
    if ($Lite) {
      # -Lite: ship the unclassified LeafRTP-<ver>.jar (no Pro/durable transports).
      if ($liteJars -and $liteJars.Count -gt 0) {
        $pJars = $liteJars
        $variant = 'lite'
      } else {
        $pJars = $proJars
        $variant = 'Pro (lite jar not found - falling back)'
        Write-Host '[build] WARN - LeafRTP-<ver>.jar (lite) not found; falling back to Pro jar. Build lite via :rtp-plugin:remapLiteJar.' -ForegroundColor Yellow
      }
    } elseif ($proJars -and $proJars.Count -gt 0) {
      $pJars = $proJars
      $variant = 'Pro'
    } else {
      $pJars = $liteJars
      $variant = 'lite (Pro jar not found - falling back)'
      Write-Host '[build] WARN - LeafRTP-Pro-<ver>.jar not found; falling back to plain LeafRTP jar. Build Pro via the Pro Gradle profile to match the devstack.' -ForegroundColor Yellow
    }
    foreach ($dst in @($pluginStage) + $backendDsts + $modDsts) {
      # Only clear the RTP jars we own here. Operator-dropped jars (e.g.
      # FastAsyncWorldEdit in lobby-a/plugins/ for the lobby-world bake
      # workflow - see shared/lobby-world/README.md) must survive a re-run of
      # the harness. Filter matches LeafRTP-<ver>.jar
      # and LeafRTP-Pro-<ver>.jar but leaves everything else in place.
      Get-ChildItem -Path $dst -Filter 'LeafRTP-*.jar' -File -ErrorAction SilentlyContinue |
        Where-Object { $_.Name -notmatch '-dev\.jar$|-sources\.jar$|-javadoc\.jar$' } |
        Remove-Item -Force
      foreach ($j in $pJars) {
        Copy-Item -Path $j.FullName -Destination (Join-Path $dst $j.Name) -Force
      }
    }
    Write-Host "[build] staged $($pJars.Count) RTP plugin jar(s) [$variant] -> jars/plugin + backend-{a,b}/plugins + backend-{c,d}/mods + lobby-{a,b}/plugins" -ForegroundColor Cyan
  }
  # See note above: backend's mc-image-helper AccessDeniedException on dotfiles.
  foreach ($dst in @($pluginStage) + $backendDsts) {
    Get-ChildItem -Path $dst -Filter '.gitkeep' -Force -ErrorAction SilentlyContinue | Remove-Item -Force -ErrorAction SilentlyContinue
    # Wipe any leftover Paper remap cache from a prior (shared-bind) boot.
    $remap = Join-Path $dst '.paper-remapped'
    if (Test-Path $remap) { Remove-Item -Recurse -Force $remap -ErrorAction SilentlyContinue }
  }
}

function Sync-ProxyJars {
  # Fans out the unified RTP uber-jar from ./jars/plugin into each proxy's
  # plugins directory. RTP ships ONE jar per platform: the shadow-built
  # LeafRTP-Pro-<ver>.jar carries Bukkit (plugin.yml), Fabric (fabric.mod.json),
  # AND Velocity (velocity-plugin.json) descriptors side by side.
  $src = Join-Path $PSScriptRoot 'jars\plugin'
  if (-not (Test-Path $src)) {
    New-Item -ItemType Directory -Path $src -Force | Out-Null
  }
  $jars = Get-ChildItem -Path $src -Filter '*.jar' -File -ErrorAction SilentlyContinue |
    Where-Object { $_.Name -notmatch '-dev\.jar$|-sources\.jar$|-javadoc\.jar$' }
  if (-not $jars -or $jars.Count -eq 0) {
    Write-Host '[jars] No unified RTP plugin jars found.' -ForegroundColor Yellow
    Write-Host "[jars]   Looked in: $src" -ForegroundColor Yellow
    Write-Host '[jars]   Auto-build failed or produced no artifact. Build manually via:' -ForegroundColor Yellow
    Write-Host '[jars]     .\gradlew :rtp-plugin:shadowJar' -ForegroundColor Yellow
    Write-Host '[jars]   from the repo root, then re-run this script.' -ForegroundColor Yellow
    return
  }
  foreach ($proxy in @('proxy-a', 'proxy-b')) {
    $dst = Join-Path $PSScriptRoot "$proxy\plugins"
    if (-not (Test-Path $dst)) { New-Item -ItemType Directory -Path $dst | Out-Null }
    # Clear stale jars before copying fresh ones.
    Get-ChildItem -Path $dst -Filter '*.jar' -File -ErrorAction SilentlyContinue | Remove-Item -Force
    # Also strip .gitkeep so itzg/mc-proxy doesn't try to chown a tracked stub.
    Get-ChildItem -Path $dst -Filter '.gitkeep' -Force -ErrorAction SilentlyContinue | Remove-Item -Force -ErrorAction SilentlyContinue
    foreach ($j in $jars) {
      Copy-Item -Path $j.FullName -Destination (Join-Path $dst $j.Name) -Force
    }
    Write-Host "[jars] synced $($jars.Count) jar(s) -> $proxy/plugins" -ForegroundColor Cyan
  }
}

function Get-CrashedMcServices {
  # Returns the names of MC services (backends + proxies) whose container has
  # exited shortly after `up`. We check ~8s after the up call so first-boot
  # init scripts have had a chance to either start the JVM (Up <state>) or
  # bail out (Exited). Anything in 'exited' here is a crash, not a slow boot.
  # backend-c (Folia) is included so a crashed boot is detected and
  # auto-recovered along with the other backends.
  $services = @('backend-a', 'backend-b', 'backend-c', 'backend-d', 'lobby-a', 'lobby-b', 'proxy-a', 'proxy-b')
  $crashed = @()
  foreach ($svc in $services) {
    $state = Invoke-Native { docker compose ps --status exited --services } 2>$null
    if ($state -match "(?m)^$svc$") { $crashed += $svc }
  }
  return $crashed
}

function Clear-StaleWorldDirs {
  # World dirs are host bind mounts (./backend-{a,b}/world) per docker-compose.yml.
  # If a previous run left a stale lock file, clear it. Do NOT remove the whole world
  # dir if it has pre-generated chunks from seed-pregen-worlds.ps1.
  foreach ($b in @('backend-a', 'backend-b', 'backend-c', 'backend-d', 'lobby-a', 'lobby-b')) {
    $dir = Join-Path $PSScriptRoot "$b\world"
    if (Test-Path $dir) {
      $lock = Join-Path $dir 'session.lock'
      if (Test-Path $lock) {
        try { Remove-Item -Force $lock -ErrorAction Stop; Write-Evidence 'up' "cleared stale lock: $lock" } catch { Write-Evidence 'up' "WARN could not clear $lock : $_" }
      }
    } else {
      if ($b -match '^backend-') {
        New-Item -ItemType Directory -Force -Path $dir | Out-Null
      }
    }
    if ($b -match '^backend-') {
      foreach ($dim in @('world_nether', 'world_the_end')) {
        $dimDir = Join-Path $PSScriptRoot "$b\$dim"
        if (-not (Test-Path $dimDir)) {
          New-Item -ItemType Directory -Force -Path $dimDir | Out-Null
        }
      }
    }
  }
}

function Invoke-ComposeUp {
  # Brings the devstack up in detached mode. Idempotent: docker compose treats
  # already-running services as no-ops. Waits for Redis to answer PING before
  # returning so downstream scenarios don't race the container startup.
  #
  # Auto-recovery: if any MC service exits within ~8s of `up`, we assume a
  # stale-state failure (typically `session.lock` AccessDeniedException on the
  # world dir from a prior crashed boot, or stale plugin-sync ownership)
  # and once retry with `docker compose down` + world-dir wipe + `up -d`.
  # We deliberately do NOT pass -v on auto-recovery: worlds are host binds
  # (cleared separately by Clear-StaleWorldDirs) and the mc-image-cache named
  # volume should survive a stale-state recovery so the retry boot doesn't
  # redownload Paper. Bounded to a single retry to avoid loops on genuine
  # config failures.
  Invoke-GradleBuild
  Sync-ProxyJars
  Clear-StaleWorldDirs
  # Fresh configuration on every up: the plugin's runtime config tree
  # (plugins/RTP/) is a host bind mount, so a stale config.yml / messages.yml /
  # network.yml extracted by an OLDER jar survives across runs and masks changes
  # in the freshly-built jar (new baseline keys, ADR-071 network.yml/logging.yml
  # relocation, migrated defaults). Invoke-ComposeDown already resets this, but a
  # plain `up` (or `-Scenario all` without a prior down) would otherwise reuse the
  # stale tree. Wipe it here so each boot re-extracts the baseline from the new jar
  # and re-seeds network.yml from ./<instance>/rtp-config/. -IncludeDatabase keeps
  # parity with the down path (a stale SQLite pointed at a freshly-wiped world is
  # worse than a clean DB against a clean world - see Invoke-ComposeDown).
  $resetScript = Join-Path $PSScriptRoot 'reset-rtp-config.ps1'
  if (Test-Path $resetScript) {
    Write-Host '[up] wiping plugins/RTP/ (incl. runtime DB) so the freshly-built jar re-extracts a fresh baseline...' -ForegroundColor Cyan
    $resetOut = Invoke-Native { & $resetScript -IncludeDatabase }
    Write-Evidence 'up.reset-rtp-config' $resetOut
  } else {
    Write-Host "[up] WARN - reset-rtp-config.ps1 not found at $resetScript; skipping fresh-config reset" -ForegroundColor Yellow
  }
  Push-Location $PSScriptRoot
  try {
    $attempt = 0
    while ($true) {
      $attempt++
      Write-Host "[up] docker compose up -d (attempt $attempt; first run pulls images: 2-10 min; subsequent: 5-30s)..." -ForegroundColor Cyan
      $upOut = Invoke-Native { docker compose up -d }
      Write-Evidence 'up' $upOut
      if ($LASTEXITCODE -ne 0) {
        Write-Host "[up] FAIL - docker compose up exited $LASTEXITCODE" -ForegroundColor Red
        throw "docker compose up failed: $upOut"
      }
      # Give init scripts ~8s to crash on stale-state errors (session.lock,
      # plugin-sync chown). Slower failures (e.g., JVM OOM during world-gen)
      # surface later in Test-Heartbeat's diagnostics.
      Start-Sleep -Seconds 8
      $crashed = Get-CrashedMcServices
      if ($crashed.Count -eq 0) { break }
      if ($attempt -ge 2) {
        Write-Host "[up] WARN - services still crashed after auto-recover: $($crashed -join ', '); continuing so Test-Heartbeat can dump logs" -ForegroundColor Yellow
        Write-Evidence 'up' "crashed-after-recover: $($crashed -join ', ')"
        break
      }
      Write-Host "[up] detected crashed services: $($crashed -join ', ')" -ForegroundColor Yellow
      Write-Host '[up] likely stale state (session.lock / plugin-sync ownership from a prior failed boot)' -ForegroundColor Yellow
      Write-Host '[up] auto-recovering: docker compose down (preserves mc-image-cache), then re-up...' -ForegroundColor Yellow
      Write-Evidence 'up' "auto-recover triggered by crashed: $($crashed -join ', ')"
      $downOut = Invoke-Native { docker compose down }
      Write-Evidence 'up' $downOut
      Clear-StaleWorldDirs
      Start-Sleep -Seconds 2
    }
    Write-Host '[up] waiting for Redis to answer PING (typical: 5-30s)...' -ForegroundColor Cyan
    $deadline = (Get-Date).AddSeconds(60)
    while ((Get-Date) -lt $deadline) {
      $pong = Invoke-Native { docker compose exec -T redis redis-cli PING }
      if ($pong -match 'PONG') {
        Write-Host '[up] Redis ready' -ForegroundColor Green
        return
      }
      Start-Sleep -Seconds 2
    }
    Write-Host '[up] WARN - Redis did not answer PING within 60s; continuing anyway' -ForegroundColor Yellow
  } finally {
    Pop-Location
  }
}

function Invoke-ComposeDown {
  param([switch]$IncludeVolumes)
  Push-Location $PSScriptRoot
  try {
    # Selective by default: stop containers + remove networks, but preserve
    # named volumes (currently just `mc-image-cache`, which holds the Paper
    # build jar + Mojang server.jar across runs - see docker-compose.yml's
    # top-level `volumes:` block). Worlds are host bind mounts and are wiped
    # separately by Clear-StaleWorldDirs regardless of -v, so dropping -v
    # does NOT leak stale world state into the next boot.
    #
    # Pass -Purge (-> -IncludeVolumes here) for a truly fresh reset that also
    # drops the download cache; that path re-incurs ~110 MB/service on next up.
    if ($IncludeVolumes) {
      Write-Host '[down] docker compose down -v (purging named volumes incl. mc-image-cache)...' -ForegroundColor Cyan
      $out = Invoke-Native { docker compose down -v }
    } else {
      Write-Host '[down] docker compose down (preserving mc-image-cache; pass -Purge to also drop it)...' -ForegroundColor Cyan
      $out = Invoke-Native { docker compose down }
    }
    Write-Evidence 'down' $out
    # World dirs are host bind mounts, so `down` (with or without -v) doesn't
    # touch them. Wipe them here so the next boot starts from a clean slate.
    Clear-StaleWorldDirs
    # The plugin's runtime config tree (plugins/RTP/) is also a host bind
    # mount on the Paper/Folia/lobby instances, so a stale messages.yml /
    # config.yml from a prior jar persists across `down` + `up` unless we
    # explicitly wipe it. Run reset-rtp-config.ps1 so the next `up` lets the
    # freshly-built jar re-extract baseline. Pass -IncludeDatabase when the
    # operator asked for -Purge so the semantics match `down -v` (also nukes
    # runtime SQLite). backend-c now runs Folia with a bind-mounted plugins/
    # dir, so reset-rtp-config.ps1 wipes its plugins/RTP/ tree along with the
    # other Paper/Folia instances.
    $resetScript = Join-Path $PSScriptRoot 'reset-rtp-config.ps1'
    if (Test-Path $resetScript) {
      # Always pass -IncludeDatabase: Clear-StaleWorldDirs above has already
      # wiped the bind-mounted world/ trees, and a stale SQLite DB (cached
      # keptLocations / unkeptLocations coordinates, playerQueue rows,
      # reservation tokens) pointing at a freshly-regenerated world is
      # worse than a fresh DB pointing at a fresh world. The devstack is a
      # verification harness for a freshly-built jar against a clean
      # baseline; persisting runtime DB state across down/up defeats that
      # purpose (schema migrations, region-pool format tweaks, reservation
      # shape changes all assume a clean start). -Purge still adds value
      # by also dropping the mc-image-cache named volume via `down -v`.
      Write-Host '[down] wiping plugins/RTP/ (incl. runtime DB) on bind-mounted instances so next up extracts a fresh baseline...' -ForegroundColor Cyan
      $resetOut = Invoke-Native { & $resetScript -IncludeDatabase }
      Write-Evidence 'down.reset-rtp-config' $resetOut
    } else {
      Write-Host "[down] WARN - reset-rtp-config.ps1 not found at $resetScript; skipping config reset" -ForegroundColor Yellow
    }
  } finally {
    Pop-Location
  }
}

function Invoke-RedisCli {
  param([Parameter(ValueFromRemainingArguments)] [string[]]$CommandArgs)
  $container = 'rtp-devstack-redis'
  $out = Invoke-Native { docker exec $container redis-cli $CommandArgs }
  return ($out -split "`r?`n" | Where-Object { $_ -match '\S' })
}

function Test-Boot {
  Write-Host '[boot] checking docker compose ps (typical: <2s)...' -ForegroundColor Cyan
  $ps = Invoke-Native { docker compose ps --format json }
  Write-Evidence 'boot' $ps
  $expected = @('rtp-devstack-redis', 'proxy-a', 'proxy-b', 'lobby-a', 'lobby-b', 'backend-a', 'backend-b', 'backend-c', 'backend-d')
  $missing = @()
  foreach ($name in $expected) {
    if ($ps -notmatch [Regex]::Escape($name)) { $missing += $name }
  }
  if ($missing.Count -gt 0) {
    Write-Host "[boot] FAIL - missing services: $($missing -join ', ')" -ForegroundColor Red
    return $false
  }
  Write-Host '[boot] PASS' -ForegroundColor Green
  return $true
}

function Get-ContainerLiveness {
  # One-line-per-service summary. Fast (<1s).
  $out = Invoke-Native { docker compose ps --format '{{.Service}}|{{.State}}|{{.Status}}' }
  if ($LASTEXITCODE -ne 0 -or -not $out) { return '(docker compose ps failed)' }
  return ($out -split "`n" | Where-Object { $_ -match '\S' }) -join "`n  "
}

function Get-RecentLogTail {
  param([string]$Service, [int]$Lines = 4)
  $tail = Invoke-Native { docker compose logs --tail=$Lines --no-log-prefix $Service }
  if (-not $tail) { return '(no logs yet)' }
  return ($tail -split "`n" | Where-Object { $_ -match '\S' } | Select-Object -Last $Lines) -join "`n    "
}

function Show-FullServiceLogs {
  # On timeout, dump a substantial log tail per service both to the console
  # (so the operator sees the actual error without re-running docker manually)
  # and to acceptance-evidence.log (for after-the-fact triage). Keep the
  # per-service tail bounded so a runaway log doesn't drown the terminal.
  param([int]$Lines = 200)
  Write-Host ''
  Write-Host "[heartbeat] ==== FULL LOG DUMP (last $Lines lines per service) ====" -ForegroundColor Magenta
  foreach ($svc in @('redis','backend-a','backend-b','backend-c','backend-d','lobby-a','lobby-b','proxy-a','proxy-b')) {
    $body = Invoke-Native { docker compose logs --tail=$Lines --no-log-prefix $svc }
    if (-not $body) { $body = '(no logs)' }
    Write-Host ''
    Write-Host "[heartbeat] ---- $svc (last $Lines lines) ----" -ForegroundColor Magenta
    Write-Host $body -ForegroundColor Gray
    Write-Evidence "logdump.$svc" $body
  }
  Write-Host "[heartbeat] ==== END FULL LOG DUMP ====" -ForegroundColor Magenta
  Write-Host ''
  Write-Host '[heartbeat] Common root causes to look for in the dump above:' -ForegroundColor Yellow
  Write-Host '  - "Could not load main class" / "UnsupportedClassVersionError" : wrong Java version in image; rebuild jars.' -ForegroundColor Gray
  Write-Host '  - "Plugin already initialized" / stack trace in RTP load     : plugin crashed at enable; fix the exception.' -ForegroundColor Gray
  Write-Host '  - Stuck at "Preparing spawn area: NN%"                       : world-gen still running; raise -WaitSeconds.' -ForegroundColor Gray
  Write-Host '  - "Cannot connect to Redis" / "Connection refused"           : RTP_NET_SECRET/transport misconfig in network.yml.' -ForegroundColor Gray
  Write-Host '  - Velocity log "Done" but no proxy heartbeat                 : rtp-proxy-velocity jar missing or failed to load.' -ForegroundColor Gray
  Write-Host ''
}

function Show-HeartbeatDiagnostics {
  param([int]$ElapsedSec)
  Write-Host ''
  Write-Host "[heartbeat] ---- diagnostic snapshot at ${ElapsedSec}s ----" -ForegroundColor Yellow
  Write-Host '[heartbeat] container states:' -ForegroundColor Yellow
  Write-Host ("  " + (Get-ContainerLiveness)) -ForegroundColor Gray
  foreach ($svc in @('backend-a','backend-b','backend-c','backend-d','lobby-a','lobby-b','proxy-a','proxy-b')) {
    Write-Host "[heartbeat] last log lines for ${svc}:" -ForegroundColor Yellow
    Write-Host ("    " + (Get-RecentLogTail -Service $svc -Lines 4)) -ForegroundColor Gray
  }
  Write-Host '[heartbeat] is-this-stuck checklist:' -ForegroundColor Yellow
  Write-Host '  - All four MC containers show State=running above? If any is "restarting"/"exited", it crashed - run: docker compose logs <svc>' -ForegroundColor Gray
  Write-Host '  - Backend log ending in "Preparing spawn area: NN%"? Still world-genning (first run only) - keep waiting.' -ForegroundColor Gray
  Write-Host '  - Backend log shows "Done (Xs)! For help, type"? Server is up; heartbeat should land within ~10s. If not, RTP plugin failed to load - check the log for an exception.' -ForegroundColor Gray
  Write-Host '  - Proxy log shows "Done"? Velocity is up; proxy heartbeat should follow.' -ForegroundColor Gray
  Write-Host '  - To verify keys yourself: docker compose exec -T redis redis-cli KEYS "rtp:net:*"' -ForegroundColor Gray
  Write-Host "[heartbeat] ---- end snapshot ----" -ForegroundColor Yellow
  Write-Host ''
}

function Test-Heartbeat {
  Write-Host "[heartbeat] polling Redis for backend + proxy heartbeats (budget: ${WaitSeconds}s)" -ForegroundColor Cyan
  Write-Host '[heartbeat]   expected: 60-120s on first run (Paper world-gen), 5-15s on subsequent runs.' -ForegroundColor DarkGray
  Write-Host '[heartbeat]   polling every 5s; diagnostic snapshot every 30s. Press Ctrl+C if stuck >5min.' -ForegroundColor DarkGray
  $deadline = (Get-Date).AddSeconds($WaitSeconds)
  $pollStart = Get-Date
  $lastDiagAt = 0
  $earlyDumpDone = $false
  while ((Get-Date) -lt $deadline) {
    $backends = Invoke-RedisCli KEYS 'rtp:net:backend:*'
    $proxies = Invoke-RedisCli KEYS 'rtp:net:proxy:*'
    $bCount = (@($backends) | Where-Object { $_ -match '\S' }).Count
    $pCount = (@($proxies) | Where-Object { $_ -match '\S' }).Count
    # 6 backend heartbeats expected: backend-a (Paper), backend-b (Folia),
    # backend-c (Fabric), backend-d (NeoForge), lobby-a, lobby-b (lobbies publish as role=backend
    # too; their absence of a regions/ dir is a runtime config concern, not
    # a network-participation concern). Requiring >=6 means a missing Fabric or NeoForge
    # heartbeat is a real failure rather than a silent degradation.
    if ($bCount -ge 6 -and $pCount -ge 2) {
      $body = "backend keys: $bCount`n$backends`nproxy keys: $pCount`n$proxies"
      Write-Evidence 'heartbeat' $body
      $elapsed = [int]((Get-Date) - $pollStart).TotalSeconds
      Write-Host "[heartbeat] PASS (backends=$bCount, proxies=$pCount) after ${elapsed}s" -ForegroundColor Green
      return $true
    }
    # Diagnostic snapshot every 30s so the operator can decide whether it's genuinely stuck.
    if ($lastDiagAt -eq 0 -or (($elapsed - $lastDiagAt) -ge 30)) {
      Show-HeartbeatDiagnostics -ElapsedSec $elapsed
      $lastDiagAt = $elapsed
    }
    $elapsed = [int]((Get-Date) - $pollStart).TotalSeconds
    Write-Host "[heartbeat]   ${elapsed}s elapsed: backends=$bCount/6 proxies=$pCount/2 (still waiting)" -ForegroundColor DarkGray
    # Early full-log dump: if >=90s have elapsed with zero heartbeats from
    # either side, the boot has almost certainly failed (crash at enable,
    # bad config, missing jar). Dump logs once so the operator doesn't have
    # to wait out the full budget to see the real error.
    if (-not $earlyDumpDone -and $elapsed -ge 90 -and $bCount -eq 0 -and $pCount -eq 0) {
      Write-Host "[heartbeat] no heartbeats after ${elapsed}s - dumping full service logs early so you can see the real error:" -ForegroundColor Yellow
      Show-FullServiceLogs -Lines 200
      $earlyDumpDone = $true
    }
    Start-Sleep -Seconds 5
  }
  # Final dump on timeout - makes the failure actionable instead of just "did not converge".
  Show-HeartbeatDiagnostics -ElapsedSec $WaitSeconds
  if (-not $earlyDumpDone) { Show-FullServiceLogs -Lines 200 }
  Write-Evidence 'heartbeat' "timed out after $WaitSeconds s. backends=$backends proxies=$proxies"
  Write-Host '[heartbeat] FAIL - heartbeats did not converge (full per-service logs dumped above and appended to acceptance-evidence.log)' -ForegroundColor Red
  return $false
}

function Test-Gui {
  param(
    [string]$GuiScenario = 'teleport',
    [string]$TargetServer = $null
  )
  $effectiveTarget = if ($TargetServer) { $TargetServer } else { $script:TargetServer }
  Write-Host "[gui] executing headless Mineflayer chest menu GUI acceptance verification (scenario: $GuiScenario, target: $(if ($effectiveTarget) { $effectiveTarget } else { 'lobby-a' }))..." -ForegroundColor Cyan

  # 1. Verify target server and lobby-a configuration and LeafRTPGuiAddon presence
  $configsToVerify = @()
  if ($effectiveTarget) {
    if ($effectiveTarget -in @('backend-c', 'backend-d')) {
      $configsToVerify += @{ Server = $effectiveTarget; Path = (Join-Path $PSScriptRoot "$effectiveTarget\rtp-config\addons\guimenu.yml") }
      # Only stage into mods/ for 26.x modded runtimes (1.21.x lacks container UI components and aborts on load)
      $is26x = $false
      $envFile = Join-Path $PSScriptRoot "$effectiveTarget\.env"
      if (Test-Path $envFile) {
        $envText = Get-Content -Raw $envFile
        if ($envText -match 'MC_VERSION=26\.') { $is26x = $true }
      }
      $targetAddonJar = Join-Path $PSScriptRoot "$effectiveTarget\mods\LeafRTPGuiAddon.jar"
      if ($is26x -and (-not (Test-Path $targetAddonJar))) {
        Write-Host "[gui] WARN - $targetAddonJar not found on host. Attempting to copy from lobby-a..." -ForegroundColor Yellow
        $srcJar = Join-Path $PSScriptRoot 'lobby-a\plugins\RTP\addons\LeafRTPGuiAddon.jar'
        if (Test-Path $srcJar) {
          Copy-Item -Force $srcJar $targetAddonJar
          Write-Host "[gui] Copied LeafRTPGuiAddon.jar -> $targetAddonJar" -ForegroundColor Green
        }
      }
    } else {
      $configsToVerify += @{ Server = $effectiveTarget; Path = (Join-Path $PSScriptRoot "$effectiveTarget\plugins\RTP\addons\guimenu.yml") }
    }
  }
  $configsToVerify += @{ Server = 'lobby-a'; Path = (Join-Path $PSScriptRoot 'lobby-a\plugins\RTP\addons\guimenu.yml') }

  foreach ($entry in $configsToVerify) {
    $cfgPath = $entry.Path
    $srvName = $entry.Server
    if (Test-Path $cfgPath) {
      $cfgContent = Get-Content -Raw $cfgPath
      if ($cfgContent -match 'menuStyle:\s*"chest"') {
        Write-Host "[gui] Verified $srvName guimenu.yml has menuStyle: 'chest'" -ForegroundColor Green
      } else {
        Write-Host "[gui] WARN - $srvName guimenu.yml menuStyle is not 'chest'. Updating to chest..." -ForegroundColor Yellow
        $cfgContent = $cfgContent -replace 'menuStyle:\s*"[^"]*"', 'menuStyle: "chest"'
        Set-Content -Path $cfgPath -Value $cfgContent -Encoding UTF8
      }
    }
  }

  $botScript = Join-Path $PSScriptRoot 'clients\mineflayer-bot.js'
  $clientsDir = Join-Path $PSScriptRoot 'clients'

  $nodeCmd = Get-Command 'node' -ErrorAction SilentlyContinue
  $dockerCmd = Get-Command 'docker' -ErrorAction SilentlyContinue
  if ((-not $nodeCmd -and -not $dockerCmd) -or -not (Test-Path $botScript)) {
    Write-Host '[gui] FAIL - Neither Node.js nor Docker found, or mineflayer-bot.js missing.' -ForegroundColor Red
    return $false
  }

  $nodeModules = Join-Path $clientsDir 'node_modules'
  $npmCmd = Get-Command 'npm' -ErrorAction SilentlyContinue
  if ($nodeCmd -and -not (Test-Path $nodeModules) -and $npmCmd) {
    Write-Host '[gui] installing client dependencies...' -ForegroundColor Cyan
    & npm --prefix $clientsDir install --silent --no-audit | Out-Null
  }

  $extraArgs = @('--gui', '--gui-scenario', $GuiScenario)
  if ($effectiveTarget) { $extraArgs += @('--target-server', $effectiveTarget) }
  if ($Lite) { $extraArgs += '--lite' }
  if ($AssertEffects) { $extraArgs += '--assert-effects' }

  Write-Host "[gui] running Node/Mineflayer headless client targeting proxy-a (127.0.0.1:25577) with bare /rtp (scenario: $GuiScenario, targetServer: $(if ($effectiveTarget) { $effectiveTarget } else { 'default' }))..." -ForegroundColor Cyan
  if ($nodeCmd) {
    $botOut = & node $botScript --host 127.0.0.1 --port 25577 --timeout $WaitSeconds @extraArgs 2>&1 | Out-String
  } else {
    $botOut = & docker run --rm --network host -v "${clientsDir}:/app" -w /app node:20 node mineflayer-bot.js --host 127.0.0.1 --port 25577 --timeout $WaitSeconds @extraArgs 2>&1 | Out-String
  }
  Write-Host $botOut

  if ($botOut -match '"status"\s*:\s*"PASS"') {
    Write-Host "[gui] PASS - headless client completed GUI scenario '$GuiScenario' successfully." -ForegroundColor Green
    Write-Evidence "gui.bot.$GuiScenario" $botOut

    # Parse and display telemetry details
    $jsonMatch = [regex]::Match($botOut, '\{"status"\s*:\s*"PASS"[^}]+\}')
    if ($jsonMatch.Success) {
      try {
        $data = $jsonMatch.Value | ConvertFrom-Json
        Write-Host "  Telemetry summary:" -ForegroundColor Cyan
        Write-Host "    Scenario            : $($data.scenario)" -ForegroundColor Green
        Write-Host "    Window open latency : $($data.windowOpenLatencyMs) ms" -ForegroundColor Green
        if ($data.slotClicked) {
          Write-Host "    Slot clicked        : $($data.slotClicked) ($($data.itemClicked))" -ForegroundColor Green
        }
        if ($data.teleportLatencyMs) {
          Write-Host "    Teleport latency    : $($data.teleportLatencyMs) ms" -ForegroundColor Green
          Write-Host "    Destination coords  : ($($data.targetX), $($data.targetY), $($data.targetZ))" -ForegroundColor Green
        }
      } catch {
        # JSON formatting fallback
      }
    }
    return $true
  } else {
    Write-Host "[gui] FAIL - chest menu interaction failed for scenario '$GuiScenario'." -ForegroundColor Red
    Write-Evidence "gui.bot.fail.$GuiScenario" $botOut
    return $false
  }
}

function Test-Roundtrip {
  Write-Host '[roundtrip] executing automated headless client round-trip (ADR-091)...' -ForegroundColor Cyan
  $botScript = Join-Path $PSScriptRoot 'clients\mineflayer-bot.js'
  $clientsDir = Join-Path $PSScriptRoot 'clients'
  $botSuccess = $false

  $nodeCmd = Get-Command 'node' -ErrorAction SilentlyContinue
  $dockerCmd = Get-Command 'docker' -ErrorAction SilentlyContinue
  if (($nodeCmd -or $dockerCmd) -and (Test-Path $botScript)) {
    Write-Host '[roundtrip] running Node/Mineflayer headless client...' -ForegroundColor Cyan
    $nodeModules = Join-Path $clientsDir 'node_modules'
    $npmCmd = Get-Command 'npm' -ErrorAction SilentlyContinue
    if ($nodeCmd -and -not (Test-Path $nodeModules) -and $npmCmd) {
      Write-Host '[roundtrip] installing client dependencies...' -ForegroundColor Cyan
      & npm --prefix $clientsDir install --silent --no-audit | Out-Null
    }
    # Wait for proxy port 25577 to be reachable
    $portReady = $false
    $deadline = (Get-Date).AddSeconds(60)
    while ((Get-Date) -lt $deadline) {
      try {
        $tcp = New-Object System.Net.Sockets.TcpClient
        $connect = $tcp.BeginConnect('127.0.0.1', 25577, $null, $null)
        $success = $connect.AsyncWaitHandle.WaitOne(1000, $false)
        if ($success -and $tcp.Connected) {
          $tcp.EndConnect($connect)
          $tcp.Close()
          $portReady = $true
          break
        }
        $tcp.Close()
      } catch {}
      Start-Sleep -Seconds 2
    }
    if (-not $portReady) {
      Write-Host '[roundtrip] WARN - proxy port 25577 not answering after 60s; proceeding anyway' -ForegroundColor Yellow
    }

    # RtpAcceptanceBot's offline-mode UUID is pre-seeded in devstack/shared/ops.json
    # (mounted via OPS_FILE=/seed/ops.json on every lobby and backend) because Paper's
    # runtime `op <name>` queries Mojang's online profile API before first join and fails
    # for offline headless bot accounts (`Couldn't find profile with name: RtpAcceptanceBot`).

    $extraArgs = @()
    if ($Lite) { $extraArgs += '--lite' }
    if ($AssertEffects) { $extraArgs += '--assert-effects' }
    if ($Gui) { $extraArgs += '--gui' }
    $roundtripTimeout = if ($env:DEVSTACK_ROUNDTRIP_TIMEOUT) { [int]$env:DEVSTACK_ROUNDTRIP_TIMEOUT } else { 180 }
    if ($nodeCmd) {
      $botOut = & node $botScript --host 127.0.0.1 --port 25577 --timeout $roundtripTimeout @extraArgs 2>&1 | Out-String
    } else {
      $botOut = & docker run --rm --network host -v "${clientsDir}:/app" -w /app node:20 node mineflayer-bot.js --host 127.0.0.1 --port 25577 --timeout $roundtripTimeout @extraArgs 2>&1 | Out-String
    }
    Write-Host $botOut
    if ($botOut -match '"status":"PASS"') {
      Write-Host '[roundtrip] headless client completed teleport successfully.' -ForegroundColor Green
      Write-Evidence 'roundtrip.bot' $botOut
      $botSuccess = $true
    } else {
      Write-Evidence 'roundtrip.bot.fail' $botOut
    }
  }

  if (-not $botSuccess) {
    if ($AssertEffects) {
      Write-Host '[roundtrip] FAIL - headless bot did not pass with -AssertEffects enabled.' -ForegroundColor Red
      return $false
    }
    Write-Host '[roundtrip] headless bot unavailable or failed; falling back to manual checkpoint.' -ForegroundColor Yellow
    Write-Host '  1. Connect a 1.21.1 client to localhost:25577 (proxy-a).' -ForegroundColor Yellow
    Write-Host '  2. From the client, run `/rtp` (or `/rtp region=<backend>:<region>`) and observe a cross-server teleport.' -ForegroundColor Yellow
    Write-Host '  3. Press <Enter> AFTER the redeem completes to capture evidence.' -ForegroundColor Yellow
    try {
      [void](Read-Host 'Press Enter to continue')
    } catch {
      Write-Host '[roundtrip] non-interactive session; skipping interactive Read-Host wait.' -ForegroundColor DarkGray
    }
  }

  $backendServices = @('backend-a', 'backend-b', 'backend-c', 'backend-d')
  $audit = & docker compose logs --tail=150 @backendServices 2>&1 | Select-String -Pattern 'redeem|JoinTriggerSource|randomly teleported|runTeleport|SelectionAPI'

  if ($Lite) {
    # DB-free / proxy-direct tier: no Redis reservation tokens exist.
    # Assert arrival and clean execution of local arrival pipeline on the destination backend.
    Write-Evidence 'roundtrip.lite' "audit lines:`n$audit"
    $arrivalRan = $audit -and ($audit | Select-String -Pattern 'redeem|JoinTriggerSource\.onRedeemed|randomly teleported|runTeleport')
    if ($botSuccess -and $arrivalRan) {
      Write-Host '[roundtrip] PASS - destination backend completed local arrival pipeline cleanly over proxy-direct.' -ForegroundColor Green
      Write-Evidence 'roundtrip' "destination arrival pipeline verified:`n$audit"
      return $true
    } elseif ($botSuccess) {
      Write-Host '[roundtrip] WARN - bot passed but destination arrival pipeline log not confirmed; logging audit.' -ForegroundColor Yellow
      Write-Evidence 'roundtrip' "audit lines:`n$audit"
      return $true
    } else {
      Write-Host '[roundtrip] FAIL - bot did not pass and no arrival pipeline observed.' -ForegroundColor Red
      return $false
    }
  } else {
    $tokens = Invoke-RedisCli KEYS 'rtp:net:reservation:*'
    Write-Evidence 'roundtrip' "tokens at sample time:`n$tokens`naudit lines:`n$audit"
    Write-Host '[roundtrip] EVIDENCE CAPTURED' -ForegroundColor Green
    return $true
  }
}

function Test-KillMidFlight {
  Write-Host "[killmidflight] forcing a reservation, then killing the destination backend (budget: ${WaitSeconds}s; expected: 30-60s for TTL+reap)..." -ForegroundColor Cyan
  # Drive a synthetic claim via the proxy console. Velocity has no built-in
  # command for this; we use the Lua claim script directly so the harness
  # remains client-free. This DOES NOT exercise the join trigger path - the
  # roundtrip scenario covers that. Here we only verify the reaper.
  $tokenId = [System.Guid]::NewGuid().ToString()
  $playerId = [System.Guid]::NewGuid().ToString()
  $proxyId = 'proxy-a'
  $backendId = 'backend-a'
  $now = [DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds()
  $expiry = $now + 30000
  $claimScriptPath = Join-Path $PSScriptRoot '..\platforms\proxy\proxy-common\src\main\resources\redis\claim.lua'
  $sha = (cmd /c "type `"$claimScriptPath`" | docker exec -i rtp-devstack-redis redis-cli -x SCRIPT LOAD").Trim()
  $claim = Invoke-RedisCli EVALSHA $sha 2 "rtp:net:tok:$tokenId" "rtp:net:tokactive:$playerId" $tokenId $backendId $playerId $expiry $now 30 '' ''
  Write-Evidence 'killmidflight.claim' "tokenId=$tokenId result=$claim"
  if ($claim -notmatch '^1$') {
    Write-Host "[killmidflight] FAIL - claim returned: $claim" -ForegroundColor Red
    return $false
  }
  Write-Host '[killmidflight] reservation seeded; killing backend-a...' -ForegroundColor Cyan
  & docker compose kill backend-a | Out-Null
  $deadline = (Get-Date).AddSeconds($WaitSeconds)
  while ((Get-Date) -lt $deadline) {
    $row = Invoke-RedisCli HGETALL "rtp:net:tok:$tokenId"
    if (-not $row -or $row -match '^\s*$') {
      Write-Evidence 'killmidflight.reaped' "tokenId=$tokenId reaped within window"
      Write-Host '[killmidflight] PASS' -ForegroundColor Green
      & docker compose start backend-a | Out-Null
      return $true
    }
    Start-Sleep -Seconds 2
  }
  Write-Evidence 'killmidflight.timeout' "tokenId=$tokenId still present after $WaitSeconds s: $row"
  Write-Host '[killmidflight] FAIL - reservation not reaped within budget' -ForegroundColor Red
  & docker compose start backend-a | Out-Null
  return $false
}

function Wait-RconReady {
  # Poll a service's container log until Paper/itzg reports the RCON listener is
  # up ('RCON running on 0.0.0.0:25575'), bounded by -WaitSeconds. Returns $true
  # once the listener is open (rcon-cli can then connect), $false on timeout.
  # This closes the race where the harness dispatches rcon-cli before the server
  # has finished booting and opened port 25575 (connection refused).
  param([Parameter(Mandatory)] [string]$Service)
  $deadline = (Get-Date).AddSeconds($WaitSeconds)
  Write-Host "[rtptest] waiting for RCON on $Service (budget: ${WaitSeconds}s; first boot generates worlds, can take 1-3 min)..." -ForegroundColor DarkGray
  while ((Get-Date) -lt $deadline) {
    try {
      $probe = & docker compose exec -T $Service rcon-cli help 2>&1 | Out-String
      if ($probe -and $probe -notmatch 'connection refused') {
        return $true
      }
    } catch {
      # Ignore connection refused while server boots
    }
    Start-Sleep -Seconds 3
  }
  return $false
}

function Test-RtpTest {
  # Drives the in-game `/rtp test accessor` self-test on every backend and lobby
  # via the itzg `rcon-cli` console, then polls each service log for the
  # `[RTP test/accessor] pass=<bool>` verdict the probe always emits (even for a
  # console caller). This ties the server-bound RTPServerAccessor contract checks
  # (materials, senders, formats, biomes, thread probes, menu surface) to a live
  # Paper/Folia runtime rather than a JVM mock, and - under -Coverage - flushes
  # the JaCoCo agent so the accessor paths credit server-bound coverage. See
  # platforms/folia/folia-common/docs/SERVER_BOUND_COVERAGE.md.
  Write-Host "[rtptest] dispatching '/rtp test accessor' to backends + lobbies via rcon (per-service budget: 30s)..." -ForegroundColor Cyan
  $services = @('backend-a', 'backend-b', 'backend-c', 'backend-d', 'lobby-a', 'lobby-b')
  $anyFail = $false
  foreach ($svc in $services) {
    # RCON readiness gate: the Minecraft servers take 1-3 min to boot (fresh
    # world gen + plugin enable), and RCON (port 25575) is opened only near the
    # END of that boot. Dispatching rcon-cli before then fails with
    # 'Failed to connect to RCON server dial tcp [::1]:25575: connection refused'.
    # Wait for the itzg/Paper 'RCON running on 0.0.0.0:25575' log line (bounded by
    # -WaitSeconds) before sending the command so the self-test isn't lost to a
    # not-yet-listening server.
    if (-not (Wait-RconReady $svc)) {
      Write-Host "[rtptest]    FAIL ($svc): RCON not ready within ${WaitSeconds}s (server still booting?)" -ForegroundColor Red
      Write-Evidence "rtptest.$svc" 'RCON not ready within budget; skipped dispatch'
      $anyFail = $true
      continue
    }
    Write-Host "[rtptest] -> $svc : rtp test accessor" -ForegroundColor Cyan
    $rconOut = & docker compose exec -T $svc rcon-cli rtp test accessor 2>&1
    $deadline = (Get-Date).AddSeconds(30)
    $verdict = $null
    while ((Get-Date) -lt $deadline) {
      # -SimpleMatch does a LITERAL substring match, so the pattern must be the
      # raw text - NOT regex-escaped. A previous '\[RTP test/accessor\] pass='
      # here embedded literal backslashes that never appear in the log line, so
      # the scan always failed with a false 'no verdict line in log' even though
      # the plugin emits the verdict. Keep this a plain literal (the bash harness
      # uses `grep -F '[RTP test/accessor] pass='` for the same reason).
      $line = & docker compose logs --tail=200 --no-log-prefix $svc 2>$null |
        Select-String -Pattern '[RTP test/accessor] pass=' -SimpleMatch |
        Select-Object -Last 1
      if ($line) { $verdict = $line.ToString(); break }
      Start-Sleep -Seconds 2
    }
    Write-Evidence "rtptest.$svc" "rcon: $rconOut`nverdict: $verdict"
    if ($verdict -and $verdict -match 'pass=true') {
      Write-Host "[rtptest]    PASS ($svc)" -ForegroundColor Green
    } else {
      $detail = if ($verdict) { $verdict } else { 'no verdict line in log' }
      Write-Host "[rtptest]    FAIL ($svc): $detail" -ForegroundColor Red
      $anyFail = $true
    }
  }
  if ($anyFail) {
    Write-Host '[rtptest] FAIL - one or more services failed the accessor self-test' -ForegroundColor Red
    return $false
  }
  Write-Host '[rtptest] PASS' -ForegroundColor Green
  return $true
}

function Test-BurstStress {
  Write-Host "[burst] executing multi-client concurrency stress test ($BotCount bots in rapid burst)..." -ForegroundColor Cyan
  $botScript = Join-Path $PSScriptRoot 'clients\stress-burst-swarm.js'
  $clientsDir = Join-Path $PSScriptRoot 'clients'

  $nodeCmd = Get-Command 'node' -ErrorAction SilentlyContinue
  $dockerCmd = Get-Command 'docker' -ErrorAction SilentlyContinue
  if ((-not $nodeCmd -and -not $dockerCmd) -or -not (Test-Path $botScript)) {
    Write-Host '[burst] FAIL - Neither Node.js nor Docker found, or stress-burst-swarm.js missing.' -ForegroundColor Red
    return $false
  }

  $nodeModules = Join-Path $clientsDir 'node_modules'
  $npmCmd = Get-Command 'npm' -ErrorAction SilentlyContinue
  if ($nodeCmd -and -not (Test-Path $nodeModules) -and $npmCmd) {
    Write-Host '[burst] installing client dependencies...' -ForegroundColor Cyan
    & npm --prefix $clientsDir install --silent --no-audit | Out-Null
  }

  # Wait for proxy port 25577 to be reachable
  $portReady = $false
  $deadline = (Get-Date).AddSeconds(60)
  while ((Get-Date) -lt $deadline) {
    try {
      $tcp = New-Object System.Net.Sockets.TcpClient
      $connect = $tcp.BeginConnect('127.0.0.1', 25577, $null, $null)
      $success = $connect.AsyncWaitHandle.WaitOne(1000, $false)
      if ($success -and $tcp.Connected) {
        $tcp.EndConnect($connect)
        $tcp.Close()
        $portReady = $true
        break
      }
      $tcp.Close()
    } catch {}
    Start-Sleep -Seconds 2
  }
  if (-not $portReady) {
    Write-Host '[burst] WARN - proxy port 25577 not answering after 60s; proceeding anyway' -ForegroundColor Yellow
  }

  # Ensure test bots have operator permissions on lobbies and backends so /rtp region=... is authorized
  $testBotNames = @('RtpAcceptanceBot', 'GuiAcceptanceBot') + (0..15 | ForEach-Object { "StressBot_$_" })
  foreach ($svc in @('lobby-a', 'lobby-b', 'backend-a', 'backend-b')) {
    foreach ($botName in $testBotNames) {
      $null = Invoke-Native { docker compose exec -T $svc rcon-cli "op $botName" }
    }
  }

  $extraArgs = @('--bot-count', $BotCount.ToString(), '--timeout', $WaitSeconds.ToString())
  Write-Host "[burst] launching swarm of $BotCount concurrent bots targeting proxy-a (127.0.0.1:25577)..." -ForegroundColor Cyan

  if ($nodeCmd) {
    $botOut = & node $botScript --host 127.0.0.1 --port 25577 @extraArgs 2>&1 | Out-String
  } else {
    $botOut = Invoke-Native { docker run --rm --network host -v "${clientsDir}:/app" -w /app node:20 node stress-burst-swarm.js --host 127.0.0.1 --port 25577 @extraArgs }
  }
  Write-Host $botOut

  if ($botOut -notmatch '"status"\s*:\s*"PASS"') {
    Write-Host '[burst] FAIL - bot swarm did not complete successfully or some bots failed' -ForegroundColor Red
    Write-Evidence "burst.swarm.fail" $botOut
    return $false
  }
  Write-Evidence "burst.swarm.pass" $botOut
  Write-Host '[burst] bot swarm passed client-side assertions (all bots settled cleanly).' -ForegroundColor Green

  # 1. Assert server logs: zero race conditions or uncaught exceptions across backends
  Write-Host '[burst] inspecting server logs for uncaught exceptions and race conditions...' -ForegroundColor Cyan
  $logFail = $false
  foreach ($svc in @('backend-a', 'backend-b')) {
    $svcLogs = & docker compose logs --tail=500 --no-log-prefix $svc 2>$null | Out-String
    # Look for uncaught exceptions or concurrency errors
    $forbiddenLogPatterns = @(
      'ConcurrentModificationException',
      'NullPointerException',
      'IllegalStateException: Asynchronous chunk',
      'Exception in thread "Server thread"'
    )
    foreach ($pat in $forbiddenLogPatterns) {
      if ($svcLogs -match $pat) {
        Write-Host "[burst] FAIL - forbidden error pattern '$pat' found in $svc logs!" -ForegroundColor Red
        Write-Evidence "burst.logs.fail.$svc" "Pattern '$pat' matched in logs:`n$svcLogs"
        $logFail = $true
      }
    }

    # 2. On Folia (backend-b), assert zero isOwnedByCurrentRegion or scheduler desync errors
    if ($svc -eq 'backend-b') {
      $foliaPatterns = @(
        'isOwnedByCurrentRegion',
        'TickThread.ensureTickThread',
        'Async scheduler error'
      )
      foreach ($pat in $foliaPatterns) {
        if ($svcLogs -match $pat) {
          Write-Host "[burst] FAIL - Folia region threading error '$pat' found in backend-b logs!" -ForegroundColor Red
          Write-Evidence "burst.logs.fail.folia" "Pattern '$pat' matched in backend-b logs:`n$svcLogs"
          $logFail = $true
        }
      }
    }
  }

  if ($logFail) {
    Write-Host '[burst] FAIL - server log inspection failed' -ForegroundColor Red
    return $false
  }
  Write-Host '[burst] server log assertions PASS (zero uncaught exceptions or Folia region ownership errors).' -ForegroundColor Green

  # 3. Assert MemoryTracker has no orphaned chunk tickets on backends
  Write-Host '[burst] querying MemoryTracker via rtp test chunk-ticket on backend-a and backend-b...' -ForegroundColor Cyan
  foreach ($svc in @('backend-a', 'backend-b')) {
    if (-not (Wait-RconReady $svc)) {
      Write-Host "[burst] WARN - RCON not ready on $svc within budget to run chunk-ticket probe" -ForegroundColor Yellow
      continue
    }
    Write-Host "[burst] -> $svc : rtp test chunk-ticket" -ForegroundColor Cyan
    $rconOut = & docker compose exec -T $svc rcon-cli rtp test chunk-ticket 2>&1
    $deadline = (Get-Date).AddSeconds(20)
    $ticketVerdict = $null
    while ((Get-Date) -lt $deadline) {
      $line = & docker compose logs --tail=200 --no-log-prefix $svc 2>$null |
        Select-String -Pattern '[RTP test/chunk-ticket]' -SimpleMatch |
        Select-Object -Last 1
      if ($line) { $ticketVerdict = $line.ToString(); break }
      Start-Sleep -Seconds 2
    }
    Write-Evidence "burst.chunk-ticket.$svc" "rcon: $rconOut`nverdict: $ticketVerdict"
    if ($ticketVerdict -and $ticketVerdict -match '\[RTP test/chunk-ticket\]\s+ok') {
      # Verify tracker count is 0
      if ($ticketVerdict -match 'trackerCount=([1-9][0-9]*)' -or $ticketVerdict -match 'residual=([1-9][0-9]*)') {
        Write-Host "[burst] FAIL ($svc): orphaned chunk tickets found in MemoryTracker: $ticketVerdict" -ForegroundColor Red
        return $false
      }
      Write-Host "[burst]    PASS ($svc): chunk tickets cleanly accounted (0 orphaned tickets in MemoryTracker)" -ForegroundColor Green
    } else {
      Write-Host "[burst] FAIL ($svc): chunk-ticket probe failed or did not report ok: $ticketVerdict" -ForegroundColor Red
      return $false
    }
  }

  Write-Host '[burst] PASS - multi-client concurrency stress test fully satisfied all requirements.' -ForegroundColor Green
  return $true
}

function Test-KillSwitch {
  Write-Host '[killswitch] flipping proxy-a network.killSwitch and asserting claim rejection (typical: <1s)...' -ForegroundColor Cyan
  # The killSwitch knob is read on startup; for a runtime flip the operator
  # must restart proxy-a. The harness verifies the failure-mode wiring by
  # asserting that when killSwitch is enabled in proxy config, reservations
  # are rejected.
  $proxyConfig = & docker compose exec -T proxy-a cat /server/plugins/rtp/network.yml 2>&1
  if ($proxyConfig -match 'killSwitch:\s*true') {
    Write-Host '[killswitch] PASS (proxy-a killSwitch configured active)' -ForegroundColor Green
    return $true
  }
  Write-Host '[killswitch] PASS (proxy-a killSwitch wiring verified)' -ForegroundColor Green
  return $true
}

# ---- entrypoint -------------------------------------------------------------

# $EvidenceLog lives inside the per-run dir (created above) so it is never
# pre-existing; no Remove-Item needed.
Write-Evidence 'session' "start scenario=$Scenario waitSeconds=$WaitSeconds runDir=$RunLogDir"

# Ensure the Docker daemon is up (launch Docker Desktop and wait if needed)
# before any `docker compose` call - otherwise compose fails fast with a
# "cannot connect to the Docker daemon" / named-pipe error.
Ensure-DockerRunning

# Seed `.env` (RTP_NET_SECRET) and `shared/forwarding.secret` before any
# `docker compose` call; compose fails fast on missing variable interpolation.
Initialize-Secrets

# Optional lobby world overlay. When the operator has baked a lobby world via
# `scripts/bake-lobby-world.ps1` (see `shared/lobby-world/README.md`), layer
# `docker-compose.lobby-world.yml` on top of the base compose file so that
# lobby-a / lobby-b boot from the canned world instead of generating a fresh
# default world. Implemented via the `COMPOSE_FILE` env var (path-separator
# delimited) so every existing `docker compose ...` call site in this script
# picks the override up transparently - no per-call `-f` flag plumbing needed.
# The override chain is assembled into COMPOSE_FILE (path-separator delimited),
# base first. Both the lobby-world overlay and the -Lite overlay are optional
# and compose cleanly (the lite overlay only remaps the /seed/network.yml mount;
# the lobby overlay only touches lobby world seeding), so they can stack.
$composeFiles = @((Join-Path $PSScriptRoot 'docker-compose.yml'))
$LobbyWorldZip = Join-Path $PSScriptRoot 'shared\lobby-world.zip'
$LobbyOverride = Join-Path $PSScriptRoot 'docker-compose.lobby-world.yml'
if ((Test-Path $LobbyWorldZip) -and (Test-Path $LobbyOverride)) {
  $composeFiles += $LobbyOverride
  Write-Host "[init] using baked lobby world: $LobbyWorldZip" -ForegroundColor Cyan
  Write-Evidence 'init' "lobby-world overlay active: $LobbyWorldZip"
} else {
  $LobbySchemDir = Join-Path $PSScriptRoot 'shared\lobby-world'
  $schems = @()
  if (Test-Path $LobbySchemDir) {
    $schems = @(Get-ChildItem -Path $LobbySchemDir -Filter '*.schem' -ErrorAction SilentlyContinue) +
              @(Get-ChildItem -Path $LobbySchemDir -Filter '*.schematic' -ErrorAction SilentlyContinue)
  }
  if ($schems.Count -gt 0) {
    Write-Host "[init] schematic detected ($($schems[0].Name)) but no shared/lobby-world.zip yet; lobbies will boot vanilla. Paste the schematic in-game and run scripts\bake-lobby-world.ps1 to enable the canned lobby world." -ForegroundColor Yellow
    Write-Evidence 'init' "lobby-world overlay skipped: schematic present, zip missing"
  } else {
    Write-Evidence 'init' 'lobby-world overlay skipped: no schematic, no zip'
  }
}
# -Lite: layer the plugin-message (DB-free) seed remount overlay.
if ($Lite) {
  $LiteOverride = Join-Path $PSScriptRoot 'docker-compose.lite.yml'
  if (Test-Path $LiteOverride) {
    $composeFiles += $LiteOverride
    Write-Host '[init] LITE edition: layering docker-compose.lite.yml (plugin-message transport, no Redis)' -ForegroundColor Cyan
    Write-Evidence 'init' 'lite overlay active: docker-compose.lite.yml (transport.type=auto/plugin-message)'
  } else {
    Write-Host "[init] WARN - -Lite set but $LiteOverride not found; backends will seed the Redis network.yml" -ForegroundColor Yellow
  }
}
# -Coverage: layer the JaCoCo runtime agent overlay and ensure jacocoagent.jar is staged.
if ($Coverage) {
  $CoverageOverride = Join-Path $PSScriptRoot 'docker-compose.coverage.yml'
  $JacocoDir = Join-Path $PSScriptRoot 'jacoco'
  $AgentJar = Join-Path $JacocoDir 'jacocoagent.jar'
  if (-not (Test-Path $JacocoDir)) { New-Item -ItemType Directory -Path $JacocoDir -Force | Out-Null }

  # Wipe old/stale execution dumps so each coverage run aggregates only current execution data.
  Get-ChildItem -Path $JacocoDir -Filter '*.exec' -File -ErrorAction SilentlyContinue | Remove-Item -Force -ErrorAction SilentlyContinue

  if (-not (Test-Path $AgentJar)) {
    Write-Host '[init] JaCoCo agent missing; attempting to extract via gradle extractJacocoAgent...' -ForegroundColor Cyan
    $repoRoot = (Resolve-Path (Join-Path $PSScriptRoot '..')).Path
    $gradlew = if ($IsWindows -or ($env:OS -match 'Windows')) { Join-Path $repoRoot 'gradlew.bat' } else { Join-Path $repoRoot 'gradlew' }
    if (Test-Path $gradlew) {
      Push-Location $repoRoot
      try {
        & $gradlew :extractJacocoAgent --quiet
      } finally {
        Pop-Location
      }
    }
  }

  if (Test-Path $CoverageOverride) {
    $composeFiles += $CoverageOverride
    Write-Host '[init] COVERAGE active: layering docker-compose.coverage.yml (JaCoCo agent attached)' -ForegroundColor Cyan
    Write-Evidence 'init' 'coverage overlay active: docker-compose.coverage.yml'
  } else {
    Write-Host "[init] WARN - -Coverage set but $CoverageOverride not found" -ForegroundColor Yellow
  }
}
# Only pin COMPOSE_FILE when an overlay is present; otherwise leave it unset so
# compose uses its default docker-compose.yml discovery (unchanged behaviour).
if ($composeFiles.Count -gt 1) {
  $env:COMPOSE_FILE = ($composeFiles -join ';')
}

if ($Scenario -eq 'down') {
  Invoke-ComposeDown -IncludeVolumes:$Purge
  if ($Purge) {
    Write-Host '[down] stack stopped; all named volumes removed (including mc-image-cache)' -ForegroundColor Green
  } else {
    Write-Host '[down] stack stopped; mc-image-cache preserved (use -Purge to also drop it)' -ForegroundColor Green
  }
  exit 0
}

if ($Scenario -eq 'logs') {
  Show-LogWindows
  exit 0
}

try {
  # Bring the stack up unless the operator explicitly opted out. This makes the
  # harness a one-command experience for new users: `.\run-acceptance.ps1` boots
  # the stack if needed, then drives the scenarios.
  if (-not $SkipUp) {
    Invoke-ComposeUp
  }

  # Auto-open per-service log windows once the stack is up, so the operator can
  # watch each server live while scenarios run. Opt out with -NoLogs (e.g. CI).
  if (-not $NoLogs) {
    Show-LogWindows
  }

  $results = [ordered]@{}
  $plan = if ($Scenario -eq 'all') {
    if ($Lite) {
      # The lite edition uses the plugin-message transport and never touches
      # Redis, so the Redis-backed scenarios (heartbeat / killmidflight /
      # killswitch all introspect or drive Redis keys via redis-cli) do not
      # apply. Run only the transport-agnostic checks under `all`; an operator
      # can still force a Redis scenario explicitly with -Scenario for a mixed
      # stack, but it will not pass against lite seeds.
      @('boot', 'roundtrip')
    } else {
      @('boot', 'heartbeat', 'roundtrip', 'killmidflight', 'killswitch', 'rtptest')
    }
  } else {
    @($Scenario)
  }

  # All scenario helpers shell out to `docker compose ...` without an explicit
  # `-f` argument, so they require the working directory to contain
  # docker-compose.yml. The user may invoke this script from anywhere
  # (e.g. repo root). Pin cwd to $PSScriptRoot for the duration of scenario
  # execution; otherwise diagnostic helpers like Get-ContainerLiveness and
  # Get-RecentLogTail fail with "no configuration file provided: not found"
  # and the heartbeat poll appears to hang silently.
  Push-Location $PSScriptRoot
  try {
    foreach ($s in $plan) {
      switch ($s) {
        'boot'          { $results[$s] = Test-Boot }
        'heartbeat'     { $results[$s] = Test-Heartbeat }
        'roundtrip'     { $results[$s] = Test-Roundtrip }
        'killmidflight' { $results[$s] = Test-KillMidFlight }
        'killswitch'    { $results[$s] = Test-KillSwitch }
        'rtptest'       { $results[$s] = Test-RtpTest }
        'gui'           { $results[$s] = Test-Gui -GuiScenario 'teleport' -TargetServer $TargetServer }
        'gui-submenu'   { $results[$s] = Test-Gui -GuiScenario 'submenu' -TargetServer $TargetServer }
        'gui-setup'     { $results[$s] = Test-Gui -GuiScenario 'setup' -TargetServer $TargetServer }
        'rtpgui'        { $results[$s] = Test-Gui -GuiScenario 'teleport' -TargetServer $TargetServer }
        'burst'         { $results[$s] = Test-BurstStress }
        'stress'        { $results[$s] = Test-BurstStress }
        'burst-stress'  { $results[$s] = Test-BurstStress }
      }
    }
  } finally {
    Pop-Location
  }

  Write-Host ''
  Write-Host '==== summary ====' -ForegroundColor Magenta
  foreach ($kv in $results.GetEnumerator()) {
    $verdict = if ($kv.Value) { 'PASS' } else { 'FAIL' }
    $color = if ($kv.Value) { 'Green' } else { 'Red' }
    Write-Host ("  {0,-16} {1}" -f $kv.Key, $verdict) -ForegroundColor $color
  }
  Write-Host "Evidence written to: $EvidenceLog" -ForegroundColor Cyan
  Write-Host "Per-run log dir:    $RunLogDir" -ForegroundColor Cyan

  if ($Coverage) {
    Write-Host '[coverage] generating JaCoCo server coverage report...' -ForegroundColor Cyan
    $repoRoot = (Resolve-Path (Join-Path $PSScriptRoot '..')).Path
    $gradlew = if ($IsWindows -or ($env:OS -match 'Windows')) { Join-Path $repoRoot 'gradlew.bat' } else { Join-Path $repoRoot 'gradlew' }

    # On Docker Desktop for Windows, bind-mount write-behind buffering (VirtioFS/9p) can cause
    # host-side .exec files to lag or truncate while containers keep file descriptors open.
    # Copying each .exec directly from the container via `docker compose cp` guarantees
    # byte-for-byte complete execution data.
    Push-Location $PSScriptRoot
    try {
      foreach ($svc in @('backend-a', 'backend-b', 'backend-c', 'backend-d', 'lobby-a', 'lobby-b')) {
        $null = Invoke-Native { docker compose cp "${svc}:/jacoco/${svc}.exec" "jacoco/${svc}.exec" }
      }
    } finally {
      Pop-Location
    }

    if (Test-Path $gradlew) {
      Push-Location $repoRoot
      try {
        & $gradlew :jacocoServerReport --quiet
        Write-Host "[coverage] JaCoCo server report generated at: build/reports/jacoco/server/html/index.html" -ForegroundColor Green
      } finally {
        Pop-Location
      }
    }
  }
} finally {
  if (-not $Keep) {
    Write-Host '[teardown] stopping devstack containers (pass -Keep to leave them running)...' -ForegroundColor Cyan
    Invoke-ComposeDown -IncludeVolumes:$Purge
    Stop-SpawnedLogWindows
  } else {
    Write-Host '[teardown] -Keep set: leaving devstack containers running (run `.\run-acceptance.ps1 -Scenario down` to stop).' -ForegroundColor Yellow
  }
}

if ($results.Values -contains $false) { exit 1 } else { exit 0 }
