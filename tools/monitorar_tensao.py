#!/usr/bin/env python3
"""Registra leituras de tensão enviadas por um medidor USB/serial.

O programa não mede a rede por conta própria. Requer um medidor isolado,
certificado e compatível que envie a tensão em texto pela porta serial.
"""
from __future__ import annotations

import argparse
import csv
import re
import sys
import time
from datetime import datetime
from pathlib import Path


def parse_args() -> argparse.Namespace:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--port", help="Porta serial do medidor (ex.: COM3)")
    parser.add_argument("--baud", type=int, default=9600, help="Velocidade serial (padrão: 9600)")
    parser.add_argument("--nominal", type=float, required=True,
                        help="Tensão nominal da instalação, em volts (ex.: 127 ou 220)")
    parser.add_argument("--tolerance", type=float, default=10,
                        help="Faixa percentual para sinalizar fora do intervalo (padrão: 10%%)")
    parser.add_argument("--output", default="leituras_tensao.csv", help="Arquivo CSV de saída")
    parser.add_argument("--list-ports", action="store_true", help="Lista portas seriais disponíveis")
    return parser.parse_args()


def main() -> int:
    args = parse_args()
    try:
        import serial
        from serial.tools import list_ports
    except ImportError:
        print("Falta a dependência pyserial. Instale com: python -m pip install pyserial", file=sys.stderr)
        return 2

    ports = list(list_ports.comports())
    if args.list_ports:
        if not ports:
            print("Nenhuma porta serial encontrada.")
        for port in ports:
            print(f"{port.device}: {port.description}")
        return 0
    if not args.port:
        print("Informe --port. Use --list-ports para ver as portas disponíveis.", file=sys.stderr)
        return 2
    if args.nominal <= 0 or not 0 <= args.tolerance < 100:
        print("Tensão nominal deve ser positiva e tolerância deve estar entre 0 e 100%.", file=sys.stderr)
        return 2

    # Aceita, por exemplo: 127.4, 127.4 V ou V=127,4. O protocolo exato
    # depende do medidor; valores não reconhecidos são ignorados.
    number = re.compile(r"(?<![\d.])([+-]?\d{2,3}(?:[.,]\d+)?)\s*(?:V|volt(?:s)?)?\b", re.I)
    low = args.nominal * (1 - args.tolerance / 100)
    high = args.nominal * (1 + args.tolerance / 100)
    output = Path(args.output)
    new_file = not output.exists() or output.stat().st_size == 0

    try:
        with serial.Serial(args.port, args.baud, timeout=2) as device, output.open(
            "a", newline="", encoding="utf-8"
        ) as file:
            writer = csv.writer(file)
            if new_file:
                writer.writerow(["data_hora", "tensao_V", "situacao", "leitura_original"])
            print(f"Lendo {args.port} a {args.baud} baud; faixa configurada: {low:.1f}–{high:.1f} V.")
            print(f"Salvando em {output.resolve()}. Pressione Ctrl+C para encerrar.")
            while True:
                raw = device.readline().decode("utf-8", errors="replace").strip()
                if not raw:
                    continue
                match = number.search(raw)
                if not match:
                    continue
                voltage = float(match.group(1).replace(",", "."))
                if not 50 <= voltage <= 300:
                    continue
                status = "BAIXA" if voltage < low else "ALTA" if voltage > high else "DENTRO_DA_FAIXA"
                timestamp = datetime.now().astimezone().isoformat(timespec="seconds")
                writer.writerow([timestamp, f"{voltage:.2f}", status, raw])
                file.flush()
                print(f"{timestamp}  {voltage:.1f} V  {status}")
    except KeyboardInterrupt:
        print("\nMonitoramento encerrado.")
    except (OSError, serial.SerialException) as exc:
        print(f"Não foi possível ler {args.port}: {exc}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
