# Castora Web Sharing

Use Node 24. Run `npm ci`, `npm test` and `npm run build`. Start the built service with `PUBLIC_ORIGIN=http://127.0.0.1:8080 npm start`. Open that address on the sending computer. The Android debug build can reach this local signaling service using `adb -s SERIAL reverse tcp:8080 tcp:8080`. Connect both devices to the same LAN for media.

For an installation on your own domain, set `PUBLIC_ORIGIN` to its HTTPS origin, terminate TLS at the reverse proxy, forward WebSocket upgrades and build the receiver with `-PcastoraWebOrigin=https://your-domain.example`. The service binds to loopback by default. No signaling endpoint is configured in the default release build.

Enter the receiver’s current eight-digit code, choose the browser tab, window or display to share, and approve the browser prompt. Sharing system audio depends on the browser, platform and chosen capture surface.

After building, run `python tools/build/package_web.py` from the repository root to produce `build/web-release/castora-webcast.tar.gz`. The archive includes the compiled web client and server, source, npm lockfile and Dockerfile.

Once the service is running, exercise the browser with `npm run test:browser` and `npm run test:loopback`. For a physical Android receiver run `npm run test:phone` with `WEBCAST_TEST_SERIAL` set to its ADB serial.
