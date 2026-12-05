"""Package the built web sender and the locked sources needed to rebuild it."""
from pathlib import Path
import sys
import tarfile

root = Path(__file__).resolve().parents[2]
source = root / "services/webcast"
output = Path(sys.argv[1]) if len(sys.argv) > 1 else root / "build/web-release/castora-webcast.tar.gz"
entries = (
    "README.md", "Dockerfile", ".dockerignore", "compose.yaml", "package.json", "package-lock.json",
    "index.html", "vite.config.ts", "tsconfig.json", "tsconfig.server.json", "tsconfig.tools.json",
    "contracts", "public", "src", "tools", "test", "dist/web", "dist/server",
)
if not (source / "dist/server/server/main.js").is_file() or not (source / "dist/web/index.html").is_file():
    raise SystemExit("Run npm ci and npm run build in services/webcast first.")
output.parent.mkdir(parents=True, exist_ok=True)
with tarfile.open(output, "w:gz") as bundle:
    for entry in entries:
        bundle.add(source / entry, arcname=f"castora-webcast/{entry}")
print(output)
