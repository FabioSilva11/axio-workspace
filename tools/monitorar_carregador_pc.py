#!/usr/bin/env python3
"""Registra mudanças entre alimentação externa e bateria no Windows."""
from __future__ import annotations

import argparse
import csv
import json
import subprocess
import sys
import time
from datetime import datetime
from pathlib import Path


def ler_estado() -> dict:
    # Win32_Battery fornece estado/carga; GetSystemPowerStatus sinaliza AC online.
    script = r'''
$power = Add-Type -Namespace Axio -Name NativePower -MemberDefinition @'
[System.Runtime.InteropServices.StructLayout(System.Runtime.InteropServices.LayoutKind.Sequential)]
public struct Status { public byte ACLineStatus; public byte BatteryFlag; public byte BatteryLifePercent; public byte SystemStatusFlag; public int BatteryLifeTime; public int BatteryFullLifeTime; }
[System.Runtime.InteropServices.DllImport("kernel32.dll")]
public static extern bool GetSystemPowerStatus(out Status status);
'@ -PassThru
$s = New-Object Axio.Status
[void][Axio.NativePower]::GetSystemPowerStatus([ref]$s)
$b = Get-CimInstance Win32_Battery -ErrorAction SilentlyContinue | Select-Object -First 1
[pscustomobject]@{
  ac = [int]$s.ACLineStatus
  percent = if ($s.BatteryLifePercent -le 100) { [int]$s.BatteryLifePercent } else { $null }
  batteryStatus = if ($b) { [int]$b.BatteryStatus } else { $null }
  estimatedPercent = if ($b -and $null -ne $b.EstimatedChargeRemaining) { [int]$b.EstimatedChargeRemaining } else { $null }
} | ConvertTo-Json -Compress
'''
    result = subprocess.run(
        ["powershell.exe", "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass", "-Command", script],
        capture_output=True, text=True, timeout=10, check=True,
    )
    return json.loads(result.stdout.strip().splitlines()[-1])


def fonte(ac: int) -> str:
    return {0: "BATERIA", 1: "REDE/ADAPTADOR", 255: "INDEFINIDA"}.get(ac, "INDEFINIDA")


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--interval", type=float, default=2, help="Intervalo de leitura em segundos (padrão: 2)")
    parser.add_argument("--output", default="eventos_carregador_pc.csv", help="Arquivo CSV de saída")
    args = parser.parse_args()
    if args.interval < 0.5:
        parser.error("--interval deve ser pelo menos 0.5 segundo")

    path = Path(args.output)
    new_file = not path.exists() or path.stat().st_size == 0
    try:
        with path.open("a", newline="", encoding="utf-8-sig") as file:
            writer = csv.writer(file)
            if new_file:
                writer.writerow(["data_hora", "evento", "fonte", "bateria_pct", "status_bateria"])
            last = None
            print(f"Monitorando alimentação do computador a cada {args.interval:g} s.")
            print(f"Registro: {path.resolve()} — Ctrl+C encerra.")
            while True:
                state = ler_estado()
                power_source = fonte(state["ac"])
                # Registra a primeira leitura, cada troca de fonte e alterações no nível.
                key = (state["ac"], state["percent"], state["estimatedPercent"], state["batteryStatus"])
                if key != last:
                    event = "INICIO" if last is None else (
                        "TROCA_DE_FONTE" if state["ac"] != last[0] else "ATUALIZACAO_BATERIA"
                    )
                    percent = state["percent"] if state["percent"] is not None else state["estimatedPercent"]
                    stamp = datetime.now().astimezone().isoformat(timespec="seconds")
                    writer.writerow([stamp, event, power_source, percent, state["batteryStatus"]])
                    file.flush()
                    print(f"{stamp}  {event}: {power_source}; bateria {percent if percent is not None else '?'}%")
                    last = key
                time.sleep(args.interval)
    except KeyboardInterrupt:
        print("\nMonitoramento encerrado.")
    except (OSError, subprocess.SubprocessError, json.JSONDecodeError, IndexError) as exc:
        print(f"Falha ao consultar o estado de energia do Windows: {exc}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
