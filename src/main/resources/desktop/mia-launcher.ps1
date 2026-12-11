# Starts Mia's agent-side helper as the agent's Windows user (Windows desktop mode).
#
# This script runs as the USER. It only decrypts the agent's password (DPAPI: only the user can decrypt it), starts
# the helper with it through the Secondary Logon service, and relays stdin, stdout and stderr byte for byte. It
# never reads or writes the agent's folder itself.
#
# Arguments: CREDENTIAL_FILE USER EXE ARGS, where ARGS is base64 of the helper's UTF-8 command line.

$ErrorActionPreference = 'Stop'
try {
    $credFile = $args[0]
    $user = $args[1]
    $exe = $args[2]
    $argLine = [Text.Encoding]::UTF8.GetString([Convert]::FromBase64String($args[3]))
    $psi = New-Object Diagnostics.ProcessStartInfo
    $psi.FileName = $exe
    $psi.Arguments = $argLine
    # an empty user runs the helper as the current user (Mia's tests of this relay)
    if ($user) {
        $psi.UserName = $user
        $psi.Domain = $env:COMPUTERNAME
        $psi.Password = (Get-Content -LiteralPath $credFile -Raw).Trim() | ConvertTo-SecureString
        $psi.LoadUserProfile = $true
    }
    $psi.UseShellExecute = $false
    $psi.CreateNoWindow = $true
    $psi.RedirectStandardInput = $true
    $psi.RedirectStandardOutput = $true
    $psi.RedirectStandardError = $true
    # a folder the agent can open; the helper works on absolute paths
    $psi.WorkingDirectory = [Environment]::SystemDirectory

    $p = [Diagnostics.Process]::Start($psi)
    $stdout = [Console]::OpenStandardOutput()
    $stderr = [Console]::OpenStandardError()
    $copyOut = $p.StandardOutput.BaseStream.CopyToAsync($stdout)
    $copyErr = $p.StandardError.BaseStream.CopyToAsync($stderr)
    try {
        [Console]::OpenStandardInput().CopyTo($p.StandardInput.BaseStream)
    } catch [IO.IOException] {
        # the helper stopped reading: its exit code and messages say why
    }
    try { $p.StandardInput.Close() } catch [IO.IOException] { }
    $copyOut.Wait()
    $copyErr.Wait()
    $p.WaitForExit()
    $stdout.Flush()
    exit $p.ExitCode
} catch {
    [Console]::Error.WriteLine("Cannot start the helper as ${user}: " + $_.Exception.Message)
    exit 125
}
