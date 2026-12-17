from __future__ import annotations

import json
import os
import unittest

from hub.tests.support import HubEnv


PUBLIC_FILES = {
    "index.html": "<!doctype html><title>index</title><p>public index</p>",
    "pair.html": "<!doctype html><title>pair</title><p>public pair</p>",
    "manifest.webmanifest": '{"name":"public manifest"}',
    "assets/app.js": "console.log('public js');",
    "assets/styles.css": "body { color: black; }",
    "assets/fonts/public.ttf": "public font bytes",
    "assets/icons/public.png": "public icon bytes",
    "assets/licenses/OFL-1.1.txt": "public license text",
}

DENIED_FILES = {
    "README.md": "SECRET root docs",
    "package.json": '{"secret":"SECRET root package"}',
    "app.js": "SECRET root source",
    ".env": "SECRET hidden root",
    "links/README.md": "SECRET links docs",
    "links/.hidden": "SECRET hidden links",
    "links/src/main/kotlin/Evil.kt": "SECRET kotlin source",
    "tests/api.test.mjs": "SECRET test source",
    "tests/fixture.json": '{"secret":"SECRET test fixture"}',
    "docs/guide.md": "SECRET docs guide",
    "fixtures/case.json": '{"secret":"SECRET root fixture"}',
    "assets/notes.md": "SECRET asset docs",
    "assets/source.kt": "SECRET asset kotlin",
    "assets/module.mjs": "SECRET asset esm source",
    "assets/data.json": '{"secret":"SECRET asset json"}',
    "assets/tests/unit.js": "SECRET nested asset test",
    "assets/fixtures/case.js": "SECRET nested asset fixture",
    "assets/docs/README.txt": "SECRET nested asset docs",
    "assets/src/app.js": "SECRET nested asset source",
    "assets/.hidden.js": "SECRET hidden asset",
    "assets/icons/.hidden.png": "SECRET hidden icon",
    "assets/.hidden/app.js": "SECRET hidden asset dir",
}


class StaticServingRestrictionTest(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self) -> None:
        self.env = HubEnv(remote_files={**PUBLIC_FILES, **DENIED_FILES})
        outside = self.env.root / "outside-secret.txt"
        outside.write_text("SECRET OUTSIDE FILE", encoding="utf-8")
        self.outside = outside
        self.symlinks = {
            "assets/leak.js": outside,
            "assets/fonts/leak.ttf": outside,
            "assets/licenses/leak.txt": outside,
            "assets/icons/inside-link.png": self.env.remote / "assets" / "icons" / "public.png",
        }
        for rel, target in self.symlinks.items():
            os.symlink(str(target), str(self.env.remote / rel))
        await self.env.start()

    async def asyncTearDown(self) -> None:
        await self.env.stop()

    async def assert_public(
        self,
        path: str,
        expected,
        content_type: str,
        *,
        method: str = "GET",
    ) -> None:
        status, body, headers, _ = await self.env.request(method, path)
        self.assertEqual(status, 200, (path, status, body))
        if method == "HEAD":
            self.assertIn(body, (None, ""))
        else:
            self.assertEqual(body, expected)
        self.assertTrue(headers.get("Content-Type", "").startswith(content_type), (path, headers))
        self.assertEqual(headers.get("Cache-Control"), "no-store")
        self.assertIn("default-src 'self'", headers.get("Content-Security-Policy", ""))
        self.assertIn("frame-ancestors 'none'", headers.get("Content-Security-Policy", ""))
        self.assertEqual(headers.get("Strict-Transport-Security"), "max-age=31536000")
        self.assertEqual(headers.get("X-Content-Type-Options"), "nosniff")
        self.assertEqual(headers.get("Referrer-Policy"), "no-referrer")
        self.assertEqual(headers.get("X-Frame-Options"), "DENY")
        self.assertNotIn("Access-Control-Allow-Origin", headers)

    async def assert_denied(self, path: str) -> None:
        status, body, headers, _ = await self.env.request("GET", path)
        self.assertEqual(status, 404, (path, status, body))
        self.assertIsInstance(body, dict)
        self.assertEqual(body["error"]["code"], "not_found")
        self.assertNotIn("SECRET", json.dumps(body, ensure_ascii=False))
        self.assertEqual(headers.get("Cache-Control"), "no-store")
        self.assertIn("default-src 'self'", headers.get("Content-Security-Policy", ""))
        self.assertNotIn("Access-Control-Allow-Origin", headers)

    async def test_public_routes_and_assets_served_with_security_headers(self) -> None:
        await self.assert_public("/", PUBLIC_FILES["index.html"], "text/html")
        await self.assert_public("/index.html", PUBLIC_FILES["index.html"], "text/html")
        await self.assert_public("/pair", PUBLIC_FILES["pair.html"], "text/html")
        await self.assert_public("/pair/", PUBLIC_FILES["pair.html"], "text/html")
        await self.assert_public("/pair.html", PUBLIC_FILES["pair.html"], "text/html")
        await self.assert_public(
            "/manifest.webmanifest",
            {"name": "public manifest"},
            "application/manifest+json",
        )
        await self.assert_public("/assets/app.js", PUBLIC_FILES["assets/app.js"], "text/javascript")
        await self.assert_public("/assets/styles.css", PUBLIC_FILES["assets/styles.css"], "text/css")
        await self.assert_public("/assets/fonts/public.ttf", PUBLIC_FILES["assets/fonts/public.ttf"], "font/ttf")
        await self.assert_public("/assets/icons/public.png", PUBLIC_FILES["assets/icons/public.png"], "image/png")
        await self.assert_public(
            "/assets/licenses/OFL-1.1.txt",
            PUBLIC_FILES["assets/licenses/OFL-1.1.txt"],
            "text/plain",
        )
        await self.assert_public("/assets/app.js", None, "text/javascript", method="HEAD")

        status, body, headers, _ = await self.env.request("POST", "/assets/app.js", json_body={"x": 1})
        self.assertEqual(status, 405)
        self.assertEqual(body["error"]["code"], "method_not_allowed")
        self.assertEqual(headers.get("Cache-Control"), "no-store")

    async def test_denied_tree_source_docs_fixtures_tests_and_hidden_files(self) -> None:
        denied_paths = [
            "/README.md",
            "/package.json",
            "/app.js",
            "/.env",
            "/links/README.md",
            "/links/.hidden",
            "/links/src/main/kotlin/Evil.kt",
            "/tests/api.test.mjs",
            "/tests/fixture.json",
            "/docs/guide.md",
            "/fixtures/case.json",
            "/assets",
            "/assets/",
            "/assets/notes.md",
            "/assets/source.kt",
            "/assets/module.mjs",
            "/assets/data.json",
            "/assets/tests/unit.js",
            "/assets/fixtures/case.js",
            "/assets/docs/README.txt",
            "/assets/src/app.js",
            "/assets/.hidden.js",
            "/assets/icons/.hidden.png",
            "/assets/.hidden/app.js",
            "/assets/../README.md",
            "/assets/%2e%2e/README.md",
        ]
        for path in denied_paths:
            await self.assert_denied(path)

    async def test_symlinks_inside_and_outside_public_tree_are_denied(self) -> None:
        for rel in self.symlinks:
            await self.assert_denied("/" + rel)
        self.assertEqual(self.outside.read_text(encoding="utf-8"), "SECRET OUTSIDE FILE")

    async def test_directory_symlink_and_root_document_symlink_are_denied(self) -> None:
        env = HubEnv(remote_files={"pair.html": PUBLIC_FILES["pair.html"]})
        try:
            outside_dir = env.root / "outside-assets"
            outside_dir.mkdir()
            (outside_dir / "public.ttf").write_text("SECRET SYMLINKED FONT", encoding="utf-8")
            secret_file = env.root / "secret-index.html"
            secret_file.write_text("SECRET SYMLINKED INDEX", encoding="utf-8")
            (env.remote / "assets").mkdir()
            os.symlink(str(outside_dir), str(env.remote / "assets" / "fonts"))
            os.symlink(str(secret_file), str(env.remote / "index.html"))
            await env.start()
            for path in ("/", "/index.html", "/assets/fonts/public.ttf"):
                status, body, headers, _ = await env.request("GET", path)
                self.assertEqual(status, 404, (path, status, body))
                self.assertEqual(body["error"]["code"], "not_found")
                self.assertNotIn("SECRET", json.dumps(body, ensure_ascii=False))
                self.assertEqual(headers.get("Cache-Control"), "no-store")
        finally:
            await env.stop()

    async def test_pair_aliases_fallback_to_index_when_pair_html_missing(self) -> None:
        fallback = "<!doctype html><title>fallback</title><p>fallback index</p>"
        env = HubEnv(remote_files={"index.html": fallback})
        try:
            await env.start()
            for path in ("/", "/index.html", "/pair", "/pair/", "/pair.html"):
                status, body, headers, _ = await env.request("GET", path)
                self.assertEqual(status, 200, (path, status, body))
                self.assertEqual(body, fallback)
                self.assertEqual(headers.get("Cache-Control"), "no-store")
            status, body, headers, _ = await env.request("GET", "/pair?code=12345678")
            self.assertEqual(status, 400)
            self.assertEqual(body["error"]["code"], "invalid_request")
            self.assertNotIn("12345678", json.dumps(body, ensure_ascii=False))
        finally:
            await env.stop()
