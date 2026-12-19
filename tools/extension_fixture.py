"""Serve separate APK assets to the browser tests at the native bridge paths."""

from pathlib import Path
import json
import re

from test_browser import QuietHandler


class ExtensionHandler(QuietHandler):
    def translate_path(self, path):
        match = re.fullmatch(r"/extensions/(wind|skate)/[0-9]+-[0-9]+/([a-z-]+\.(?:css|js))", path)
        if match:
            ext, name = match.groups()
            return str(Path(__file__).resolve().parents[1] / "extensions" / ext / "src/main/assets" / name)
        return super().translate_path(path)


def install_packages(page, *names):
    data = json.dumps({name: "1-1234" for name in names})
    page.add_init_script("""
        window.packages = """ + data + """;
        window.AndroidHost = {getInstalledExtensions: () => JSON.stringify(window.packages)};
    """)
