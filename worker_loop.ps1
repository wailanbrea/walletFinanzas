$log = 'C:\xampp\htdocs\walletFinanzas\worker_loop.log'
"=== loop start $(Get-Date -Format o) PID:$PID ===" | Out-File $log
while ($true) {
  "=== php start $(Get-Date -Format o) ===" | Out-File $log -Append
  & C:\xampp\php\php.exe C:\xampp\htdocs\walletFinanzas\artisan queue:work database --queue=default --sleep=3 --tries=3 --timeout=90 *>> $log
  "=== php EXIT code=$LASTEXITCODE at $(Get-Date -Format o) ===" | Out-File $log -Append
  Start-Sleep 5
}