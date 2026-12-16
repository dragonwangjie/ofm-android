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
    replacements = {
        # Han script (CJK Unified Ideographs)
        r'\p{Script=Han}': r'[\u4e00-\u9fff\u3400-\u4dbf\uf900-\ufaff]',
        # Hiragana
        r'\p{Script=Hiragana}': r'[\u3040-\u309f]',
        # Katakana  
        r'\p{Script=Katakana}': r'[\u30a0-\u30ff]',
        # General L (Letter) - broad approximation
        r'\p{L}': r'[a-zA-Z\u0080-\uffff]',
        # General N (Number) - digits
        r'\p{N}': r'[0-9\u0660-\u0669\u06f0-\u06f9]',
        # Emoji
        r'\p{Extended_Pictographic}': r'[\U0001F600-\U0001F64F\U0001F300-\U0001F5FF\U0001F680-\U0001F6FF]',
        r'\p{Emoji_Presentation}': r'[\U0001F600-\U0001F64F\U0001F300-\U0001F5FF]',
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
