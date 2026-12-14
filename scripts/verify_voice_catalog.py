#!/usr/bin/env python3
"""
Verifies all audio URLs and HTTP byte-range slices in voice_catalog.json.
Used before publishing an updated voice_catalog.json to GitHub main.
"""
import json
import sys
import urllib.request


def main():
    catalog_path = sys.argv[1] if len(sys.argv) > 1 else "voice_catalog.json"
    with open(catalog_path, "r", encoding="utf-8") as f:
        catalog = json.load(f)

    figures = catalog.get("figures", [])
    failures = 0
    for fig in figures:
        url = fig["audioUrl"]
        headers = {"User-Agent": "DebateCast-CatalogCheck/1.0"}
        if fig.get("byteEnd", 0) > fig.get("byteStart", 0):
            end = min(fig["byteEnd"], fig["byteStart"] + 16383)
            headers["Range"] = f"bytes={fig['byteStart']}-{end}"
            method = "GET"
        else:
            method = "HEAD"

        try:
            req = urllib.request.Request(url, method=method, headers=headers)
            with urllib.request.urlopen(req, timeout=15) as resp:
                status = resp.status
                ctype = resp.headers.get("Content-Type", "")
                if status not in (200, 206) or ctype.startswith("text/"):
                    print(f"[FAIL] {fig['id']:22s} HTTP {status} ({ctype})")
                    failures += 1
                else:
                    print(f"[OK]   {fig['id']:22s} HTTP {status} ({ctype})")
        except Exception as e:
            print(f"[FAIL] {fig['id']:22s} {e}")
            failures += 1

    print(f"\nChecked {len(figures)} verified figures: {len(figures) - failures} OK, {failures} failed.")
    sys.exit(1 if failures else 0)


if __name__ == "__main__":
    main()
