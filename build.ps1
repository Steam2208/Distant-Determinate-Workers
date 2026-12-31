param([string[]]$Tasks = @('build'))
$ErrorActionPreference = 'Stop'
$gradle = Join-Path $PSScriptRoot '..\virtual-ores\.downloads\gradle-distribution\gradle-8.14.3\bin\gradle.bat'
$env:GRADLE_USER_HOME = [IO.Path]::GetFullPath((Join-Path $PSScriptRoot '..\virtual-ores\.gradle-user-home'))
& $gradle -p $PSScriptRoot --offline @Tasks
exit $LASTEXITCODE
