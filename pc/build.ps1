# Compila el agente de Windows en un solo .exe
$ErrorActionPreference = "Stop"
Set-Location $PSScriptRoot

python -m pip install --upgrade --quiet pyinstaller
python -m PyInstaller --noconfirm --clean --onefile --noconsole `
    --name ControlParentalPC --distpath dist --workpath build agent.py

Write-Host ""
Write-Host "Listo: $PSScriptRoot\dist\ControlParentalPC.exe"
