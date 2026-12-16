#!/usr/bin/env python3
"""Patch Unicode property regexes to use explicit code point ranges.
This is needed when Node.js is compiled with --with-intl=none.
"""
import os
import re
import sys

def patch_file(filepath):
    """Patch a single file, replacing \p{...} with code point ranges."""
    with open(filepath, 'r', encoding='utf-8') as f:
        content = f.read()
    
    original = content
    
    # Common Unicode property replacements
    # Use \u{XXXXX} format for JS regex compatibility
    replacements = {
        # Han script (CJK Unified Ideographs)
        r'\p{Script=Han}': '[\\u{4e00}-\\u{9fff}\\u{3400}-\\u{4dbf}\\u{f900}-\\u{faff}]',
        # Hiragana
        r'\p{Script=Hiragana}': '[\\u{3040}-\\u{309f}]',
        # Katakana  
        r'\p{Script=Katakana}': '[\\u{30a0}-\\u{30ff}]',
        # General L (Letter) - broad approximation
        r'\p{L}': '[a-zA-Z\\u{0080}-\\u{ffff}]',
        # General N (Number) - digits
        r'\p{N}': '[0-9\\u{0660}-\\u{0669}\\u{06f0}-\\u{06f9}]',
        # Emoji - Extended_Pictographic
        r'\p{Extended_Pictographic}': '[\\u{1F600}-\\u{1F64F}\\u{1F300}-\\u{1F5FF}\\u{1F680}-\\u{1F6FF}]',
        # Emoji - Emoji_Presentation
        r'\p{Emoji_Presentation}': '[\\u{1F600}-\\u{1F64F}\\u{1F300}-\\u{1F5FF}]',
    }
    
    for pattern, replacement in replacements.items():
        content = content.replace(pattern, replacement)
    
    if content != original:
        with open(filepath, 'w', encoding='utf-8') as f:
            f.write(content)
        print(f"Patched: {filepath}")
        return True
    return False

def main(root_dir):
    """Recursively patch all .mjs and .js files."""
    patched = 0
    for dirpath, dirnames, filenames in os.walk(root_dir):
        # Skip node_modules, tests, frontend
        dirnames[:] = [d for d in dirnames if d not in ['node_modules', 'tests', 'frontend', '.git']]
        
        for filename in filenames:
            if filename.endswith(('.mjs', '.js')):
                filepath = os.path.join(dirpath, filename)
                if patch_file(filepath):
                    patched += 1
    
    print(f"\nTotal files patched: {patched}")

if __name__ == '__main__':
    if len(sys.argv) != 2:
        print(f"Usage: {sys.argv[0]} <root_dir>")
        sys.exit(1)
    
    main(sys.argv[1])
