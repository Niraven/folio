"""Fail if the two clients disagree about packet IDs or shared numeric constants."""
from pathlib import Path
import re

root = Path(__file__).resolve().parents[1]
swift = (root/'macos/Sources/KiriProtocol/KiriProtocol.swift').read_text()
kotlin = (root/'android/app/src/main/java/dev/kiri/protocol/KiriProtocol.kt').read_text()
bridge = (root/'macos/bridge/Sources/FolioMicBridge/main.swift').read_text()


def numbers(pattern, source):
    return {name.lower().replace('_', ''): int(value, 0)
            for name, value in re.findall(pattern, source)}


def compare(label, left, right):
    if not left or left != right:
        raise SystemExit(f'{label} mismatch: {left.items() ^ right.items()}')
    return len(left)


count = 0
for name in ('ControlType', 'MediaKind', 'FoldPosture', 'PointerKind'):
    s = swift.split('enum '+name+':', 1)[1].split('}', 1)[0]
    k = kotlin.split('enum class '+name+'(', 1)[1].split(';', 1)[0]
    count += compare(name, numbers(r'case (\w+) = (0x\w+|\d+)', s),
                     numbers(r'\b([A-Z_]+)\((0x\w+|\d+)\)', k))
count += compare('flag bits', numbers(r'let (\w+)\s*= MediaFlags\(rawValue: 1 << (\d+)', swift),
                 numbers(r'const val (\w+): Int = 1 shl (\d+)', kotlin))
s = numbers(r'let (\w+)(?:: UInt\d+)? = (0x\w+|\d+)', swift.split('public enum ControlType')[0])
k = numbers(r'const val (\w+): Int = (0x\w+|\d+)', kotlin.split('enum class ControlType')[0])
s.pop('foldvideoslicepayload')  # encoder-only limit
s['audioupport'] = int(re.search(r'sin_port = UInt16\((\d+)\)', bridge)[1])
count += compare('wire', s, k)
print(f'PASS: {count} shared constants match')
