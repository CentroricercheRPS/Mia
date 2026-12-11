# Mia's agent-side helper (Windows desktop mode).
#
# It runs AS THE AGENT'S WINDOWS USER, so everything it does is limited by the agent's rights: the user's files are
# protected by their permissions, not by this script. Mia never reads, writes or runs git in the agent's folder
# itself; it asks this helper, and treats whatever comes back as untrusted data.
#
# Arguments: CMD ROOT ARGS, where ARGS is base64 of the UTF-8 arguments joined by NUL ("_" for none).
# Lists arrive on stdin, NUL-separated (UTF-8). File contents travel as frames, little-endian:
#   int32 length of the path, the path (UTF-8, '/'-separated), int64 length of the content (-1: absent), the content.
# Messages go to stderr; stdout carries data only.

$ErrorActionPreference = 'Stop'
$Cmd = $args[0]
$Root = [IO.Path]::GetFullPath($args[1])
$Utf8 = New-Object System.Text.UTF8Encoding($false)
$Rest = @()
if ($args.Count -gt 2 -and $args[2] -ne '_') {
    $Rest = $Utf8.GetString([Convert]::FromBase64String($args[2])).Split([char]0)
}
$In = [Console]::OpenStandardInput()
$Out = [Console]::OpenStandardOutput()
$Reparse = [IO.FileAttributes]::ReparsePoint
$Dir = [IO.FileAttributes]::Directory

function Write-Err([string]$s) { [Console]::Error.WriteLine($s) }
function Write-Bytes([byte[]]$b) { $Out.Write($b, 0, $b.Length) }
function Write-Text([string]$s) { Write-Bytes $Utf8.GetBytes($s) }

function Read-AllInput {
    $ms = New-Object IO.MemoryStream
    $In.CopyTo($ms)
    return , $ms.ToArray()
}

function Read-List {
    $s = $Utf8.GetString((Read-AllInput))
    return $s.Split([char]0) | Where-Object { $_ -ne '' }
}

# A relative '/'-separated path inside the root: no "..", no drive, no stream (":"), no backslash.
function Test-Rel([string]$p) {
    if ($p -eq '' -or $p.StartsWith('/') -or $p.Contains('\') -or $p.Contains(':')) { return $false }
    foreach ($c in $p.Split('/')) { if ($c -eq '' -or $c -eq '.' -or $c -eq '..') { return $false } }
    return $true
}

function Get-Full([string]$rel) { return [IO.Path]::Combine($Root, $rel.Replace('/', '\')) }

# Attributes of a path, or $null when it does not exist.
function Get-Attr([string]$full) {
    try { return [IO.File]::GetAttributes($full) } catch { return $null }
}

# True when no existing directory between the root and [rel] (the leaf too, if asked) is a link or junction.
function Test-NoReparse([string]$rel, [bool]$leaf) {
    $parts = $rel.Split('/')
    $n = if ($leaf) { $parts.Length } else { $parts.Length - 1 }
    $cur = $Root
    for ($i = 0; $i -lt $n; $i++) {
        $cur = [IO.Path]::Combine($cur, $parts[$i])
        $a = Get-Attr $cur
        if ($null -eq $a) { return $true }
        if ($a -band $Reparse) { return $false }
    }
    return $true
}

function Get-LinkTarget([string]$full) {
    try { $t = (Get-Item -LiteralPath $full -Force).Target } catch { $t = $null }
    if ($t -is [array]) { $t = $t[0] }
    if ($null -eq $t) { return '?' }
    return ([string]$t).Replace('\', '/')
}

function Find-Git {
    $c = Get-Command git.exe -ErrorAction SilentlyContinue
    if ($c) { return $c.Source }
    foreach ($p in @("$env:ProgramFiles\Git\cmd\git.exe", "${env:ProgramFiles(x86)}\Git\cmd\git.exe")) {
        if (Test-Path -LiteralPath $p) { return $p }
    }
    throw 'git not found for the agent user'
}

function Format-Arg([string]$s) {
    if ($s -ne '' -and $s -notmatch '[\s"]') { return $s }
    $sb = New-Object Text.StringBuilder
    [void]$sb.Append('"')
    $bs = 0
    foreach ($ch in $s.ToCharArray()) {
        if ($ch -eq '\') { $bs++; continue }
        if ($ch -eq '"') { [void]$sb.Append('\' * (2 * $bs + 1)); [void]$sb.Append('"'); $bs = 0; continue }
        if ($bs) { [void]$sb.Append('\' * $bs); $bs = 0 }
        [void]$sb.Append($ch)
    }
    [void]$sb.Append('\' * (2 * $bs))
    [void]$sb.Append('"')
    return $sb.ToString()
}

# Runs git (no hooks, no fsmonitor) in the root with [stdin], copying its stdout to [to]. Returns the exit code.
function Invoke-Git([string[]]$a, [byte[]]$stdin, [IO.Stream]$to, [string]$cwd = $Root) {
    $psi = New-Object Diagnostics.ProcessStartInfo
    $psi.FileName = Find-Git
    $all = @('-c', 'core.fsmonitor=false', '-c', 'core.hooksPath=NUL', '-c', 'safe.directory=*', '-c', 'core.quotepath=false') + $a
    $psi.Arguments = ($all | ForEach-Object { Format-Arg $_ }) -join ' '
    $psi.UseShellExecute = $false
    $psi.RedirectStandardInput = $true
    $psi.RedirectStandardOutput = $true
    $psi.RedirectStandardError = $true
    $psi.WorkingDirectory = $cwd
    # git never climbs above the agent's folder into a repository around it
    $psi.EnvironmentVariables['GIT_CEILING_DIRECTORIES'] = [IO.Path]::GetDirectoryName($Root)
    $psi.EnvironmentVariables['GIT_TERMINAL_PROMPT'] = '0'
    $p = [Diagnostics.Process]::Start($psi)
    $err = $p.StandardError.ReadToEndAsync()
    $copy = $p.StandardOutput.BaseStream.CopyToAsync($to)
    if ($stdin -and $stdin.Length) { $p.StandardInput.BaseStream.Write($stdin, 0, $stdin.Length) }
    $p.StandardInput.Close()
    $copy.Wait()
    $p.WaitForExit()
    [Console]::Error.Write($err.Result)
    return $p.ExitCode
}

function Get-GitList([string[]]$a, [string]$cwd = $Root) {
    $ms = New-Object IO.MemoryStream
    $code = Invoke-Git $a $null $ms $cwd
    if ($code -ne 0) { throw "git $($a -join ' ') failed ($code)" }
    return $Utf8.GetString($ms.ToArray()).Split([char]0) | Where-Object { $_ -ne '' }
}

# Every file under the root, never entering links, junctions or .git folders. Prints "F path" / "L path".
function Get-Walk {
    $res = New-Object Collections.Generic.List[string]
    $stack = New-Object Collections.Generic.Stack[string]
    $stack.Push('')
    while ($stack.Count -gt 0) {
        $rel = $stack.Pop()
        $dirPath = if ($rel) { Get-Full $rel } else { $Root }
        foreach ($e in (New-Object IO.DirectoryInfo $dirPath).EnumerateFileSystemInfos()) {
            $r = if ($rel) { "$rel/$($e.Name)" } else { $e.Name }
            if ($e.Attributes -band $Reparse) { $res.Add("L $r"); continue }
            if ($e.Attributes -band $Dir) { if ($e.Name -ne '.git') { $stack.Push($r) }; continue }
            $res.Add("F $r")
        }
    }
    return $res
}

function Get-Kinds([string[]]$paths) {
    $res = New-Object Collections.Generic.List[string]
    foreach ($p in $paths) {
        if (-not (Test-Rel $p)) { continue }
        if (-not (Test-NoReparse $p $false)) { continue }
        $a = Get-Attr (Get-Full $p)
        if ($null -eq $a) { continue }
        if ($a -band $Reparse) { $res.Add("L $p") }
        elseif (-not ($a -band $Dir)) { $res.Add("F $p") }
    }
    return $res
}

try {
    switch ($Cmd) {
        # mkroot ROOT: creates the agent's folder
        'mkroot' { [void][IO.Directory]::CreateDirectory($Root) }

        # list ROOT MODE(git|gitignore|all) [FALLBACK for git without .git]: candidate files, "F path" or "L path" (link or junction), NUL-separated
        'list' {
            if (-not [IO.Directory]::Exists($Root)) { break }
            $mode = $Rest[0]
            if ($mode -eq 'git' -and -not (Test-Path -LiteralPath (Join-Path $Root '.git'))) {
                $mode = if ($Rest.Count -gt 1) { $Rest[1] } else { 'all' }
            }
            if ($mode -eq 'git') {
                $entries = Get-Kinds (Get-GitList @('ls-files', '-z', '--cached', '--others', '--exclude-standard'))
            } elseif ($mode -eq 'gitignore') {
                $tmp = Join-Path ([IO.Path]::GetTempPath()) ('mia-empty-' + [Guid]::NewGuid().ToString('N'))
                [void](Get-GitList @('init', '-q', $tmp) ([IO.Path]::GetTempPath()))
                try {
                    $entries = Get-Kinds (Get-GitList @("--git-dir=$tmp\.git", "--work-tree=$Root", 'ls-files', '-z', '--others', '--exclude-standard'))
                } finally { Remove-Item -LiteralPath $tmp -Recurse -Force -ErrorAction SilentlyContinue }
            } else {
                $entries = Get-Walk
            }
            foreach ($e in $entries) { Write-Text ($e + [char]0) }
        }

        # hash ROOT: "sha256<TAB>path" (links: "L:target<TAB>path") of the files listed on stdin
        'hash' {
            $sha = [Security.Cryptography.SHA256]::Create()
            foreach ($p in Read-List) {
                if (-not (Test-Rel $p) -or -not (Test-NoReparse $p $false)) { continue }
                $full = Get-Full $p
                $a = Get-Attr $full
                if ($null -eq $a) { continue }
                if ($a -band $Reparse) { Write-Text ("L:" + (Get-LinkTarget $full) + "`t" + $p + "`n"); continue }
                if ($a -band $Dir) { continue }
                try {
                    $fs = [IO.File]::Open($full, 'Open', 'Read', 'ReadWrite')
                    try { $h = $sha.ComputeHash($fs) } finally { $fs.Close() }
                } catch { Write-Err "unreadable: $p"; continue }
                Write-Text (([BitConverter]::ToString($h).Replace('-', '').ToLowerInvariant()) + "`t" + $p + "`n")
            }
        }

        # get ROOT: frames of the files listed on stdin (links, folders and missing files: length -1)
        'get' {
            $bw = New-Object IO.BinaryWriter($Out)
            foreach ($p in Read-List) {
                $data = $null
                if ((Test-Rel $p) -and (Test-NoReparse $p $true)) {
                    $full = Get-Full $p
                    $a = Get-Attr $full
                    if ($null -ne $a -and -not ($a -band $Dir)) {
                        try { $data = [IO.File]::ReadAllBytes($full) } catch { Write-Err "unreadable: $p" }
                    }
                }
                $pb = $Utf8.GetBytes($p)
                $bw.Write([int32]$pb.Length); $bw.Write($pb)
                if ($null -eq $data) { $bw.Write([int64]-1) } else { $bw.Write([int64]$data.Length); $bw.Write($data) }
            }
            $bw.Flush()
        }

        # put ROOT: writes the frames read from stdin (length -1: nothing)
        'put' {
            $br = New-Object IO.BinaryReader($In)
            while ($true) {
                try { $n = $br.ReadInt32() } catch [IO.EndOfStreamException] { break }
                $p = $Utf8.GetString($br.ReadBytes($n))
                $len = $br.ReadInt64()
                if ($len -lt 0) { continue }
                $data = $br.ReadBytes([int]$len)
                if (-not (Test-Rel $p)) { Write-Err "path rejected: $p"; continue }
                if (-not (Test-NoReparse $p $true)) { Write-Err "link in the way, not written: $p"; continue }
                $full = Get-Full $p
                [void][IO.Directory]::CreateDirectory([IO.Path]::GetDirectoryName($full))
                $a = Get-Attr $full
                if ($null -ne $a -and ($a -band [IO.FileAttributes]::ReadOnly)) { [IO.File]::SetAttributes($full, $a -bxor [IO.FileAttributes]::ReadOnly) }
                [IO.File]::WriteAllBytes($full, $data)
            }
        }

        # delete ROOT: deletes the files listed on stdin and any folders left empty
        'delete' {
            foreach ($p in Read-List) {
                if (-not (Test-Rel $p)) { Write-Err "path rejected: $p"; continue }
                if (-not (Test-NoReparse $p $false)) { continue }
                $full = Get-Full $p
                $a = Get-Attr $full
                if ($null -ne $a -and -not ($a -band $Dir)) {
                    if ($a -band [IO.FileAttributes]::ReadOnly) { [IO.File]::SetAttributes($full, $a -bxor [IO.FileAttributes]::ReadOnly) }
                    [IO.File]::Delete($full)
                }
                $d = [IO.Path]::GetDirectoryName($full)
                while ($d.Length -gt $Root.Length -and [IO.Directory]::Exists($d) -and -not [IO.Directory]::EnumerateFileSystemEntries($d).GetEnumerator().MoveNext()) {
                    [IO.Directory]::Delete($d)
                    $d = [IO.Path]::GetDirectoryName($d)
                }
            }
        }

        # rmtree ROOT: removes the agent's folder (rmdir removes junctions without entering them)
        'rmtree' {
            if ([IO.Directory]::Exists($Root)) { & cmd.exe /d /c rmdir /s /q "$Root" }
        }

        # git ROOT ARGS: git in the agent's repository; stdin and stdout pass through
        'git' {
            $stdin = Read-AllInput
            exit (Invoke-Git $Rest $stdin $Out)
        }

        # fetch-bundle ROOT REFSPEC...: fetches from the bundle on stdin (the host's branches)
        'fetch-bundle' {
            $bundle = Join-Path $Root '.git\mia-host.bundle'
            [IO.File]::WriteAllBytes($bundle, (Read-AllInput))
            try {
                $code = Invoke-Git (@('fetch', '--no-tags', '--no-write-fetch-head', '--force', '--prune', $bundle) + $Rest) $null ([Console]::OpenStandardError())
            } finally { Remove-Item -LiteralPath $bundle -Force -ErrorAction SilentlyContinue }
            exit $code
        }

        # probe ROOT PATHS: who the helper runs as, whether it can write the root, and which PATHS it can read
        'probe' {
            Write-Text ("user`t" + [Environment]::UserDomainName + '\' + [Environment]::UserName + "`n")
            try {
                [void][IO.Directory]::CreateDirectory($Root)
                $t = Join-Path $Root ('.mia-probe-' + [Guid]::NewGuid().ToString('N'))
                [IO.File]::WriteAllText($t, 'x'); [IO.File]::Delete($t)
                Write-Text ("writable`t" + $Root + "`n")
            } catch { Write-Text ("not-writable`t" + $Root + "`n") }
            foreach ($p in $Rest) {
                if ($p -eq '') { continue }
                $state = 'missing'
                try {
                    if ([IO.Directory]::Exists($p)) { [void][IO.Directory]::EnumerateFileSystemEntries($p).GetEnumerator().MoveNext(); $state = 'readable' }
                    elseif ([IO.File]::Exists($p)) { ([IO.File]::OpenRead($p)).Close(); $state = 'readable' }
                } catch [UnauthorizedAccessException] { $state = 'denied' } catch { $state = 'denied' }
                Write-Text ("$state`t$p`n")
            }
        }

        default { Write-Err "unknown command: $Cmd"; exit 2 }
    }
    $Out.Flush()
    exit 0
} catch {
    Write-Err $_.Exception.Message
    exit 1
}
