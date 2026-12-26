# Guest photo pickup

A guest scans one QR and saves separate, full-resolution pictures without signing in. The Samsung tablet still controls the Pixel over the local network. The guest phone can use cellular data. Both the Pixel and the guest need internet access.

## Try the sample

[Four photos](https://photobooth-pickup-7mxv.youngtrout4096.chatgpt.site/) · [One](https://photobooth-pickup-7mxv.youngtrout4096.chatgpt.site/?n=1) · [Seven](https://photobooth-pickup-7mxv.youngtrout4096.chatgpt.site/?n=7) · [Expired](https://photobooth-pickup-7mxv.youngtrout4096.chatgpt.site/?n=expired)

The public demo contains only stock JPEGs from [Unsplash](https://unsplash.com/license). The exact source URLs are in [demo/build.sh](demo/build.sh). It has no connection to the camera, your Google account or the private API. **Do not enter the demo address on the phone's admin page.**

| Guest phone | What to do | Test result |
| --- | --- | --- |
| Android Chrome | Tap **Save all 4 photos**. Choose **Allow** if asked. | A tester found all four in the gallery. Other devices may put them in Downloads. |
| iPhone | Tap **Save all 4 photos**, then choose the down arrow marked **Save 4 Images**. | A tester saved all four via the share sheet. Recheck the new guide with a first-time guest. |
| Samsung Internet | Try batch saving and check both Gallery and Downloads. | Pending |

Guests can tap any preview to open the original or use **Having trouble?** for one at a time. The iPhone guide uses the number in this batch. iOS controls the menu and wording. The website cannot confirm the final destination. A set of more than six photos is shown in groups to limit memory use. No files are zipped or converted.

## Run locally without credentials

Use Node 22.22.2+, 24.15+ or 26+. Start in the repository root.

```sh
cd guest
npm ci
npm test
npm run demo
npm run rehearse
```

Open the local link printed by the last command. It runs the actual server and guest page on loopback with a sample Drive adapter. The Android and Node tests share [test/pickup.json](test/pickup.json). For the static demo alone, serve the generated `dist/` folder. The demo's `?n=` selector supports 0–7 samples. Live counts come from the list.

## Connect a private booth

1. Install the test build on the Pixel. It has the label **Booth Pickup Test** and its own application ID. It needs separate password, tablet login and Google Drive setup. Keep the working booth installed. To rebuild, run `./gradlew -PpickupTest :app:assembleDebug` from the repository root with SDK 37, Build Tools 37.0.0 and a JDK 17 toolchain. Keep the debug signing key local.
2. Connect Drive in the Pixel's existing admin page. Use **Check folder** and open the root **Photobooth** folder. The ID is the part after `/folders/` in the address. Keep this folder restricted. Check for inherited permissions. Use a test account or isolated test folder for rehearsal.
3. Enable the [Drive API](https://console.cloud.google.com/apis/library/drive.googleapis.com) in a Google Cloud project. Create a [dedicated service account](https://developers.google.com/workspace/guides/create-credentials#service-account). Give its email **Viewer** access to just the booth root in Drive. It can read every session in that folder. The Pixel continues using its existing upload login.
4. Host this directory as a Node service behind HTTPS on a dedicated origin, e.g. `https://photos.example.com`. Run the commands below on the server or build the supplied Dockerfile. Supply credentials through the host's secret manager or a mounted credential file outside the repository. The service identity needs the Drive read-only scope. Never place keys in the guest page, APK or QR.
5. Configure the HTTPS proxy to pass the Authorization header and stream responses. Disable request-header logging, analytics and caching. Forward `/p`, the scripts, stylesheet and `/api/*` to the same service. Configure client rate limits at the edge. The app caps direct peers at 300 API requests per minute per process, including guests behind one proxy.
6. On the tablet open **Admin → Guest downloads**, enable **Use the private guest page**, enter the HTTPS origin only, choose 1–30 days (default 7) and save. Check the phone clock. Settings apply when a session ends.

```sh
# Run from guest/ with the real values provided privately by your host.
npm ci --omit=dev
export PHOTOBOOTH_ROOT_ID='REPLACE_WITH_ROOT_FOLDER_ID'
export GOOGLE_APPLICATION_CREDENTIALS='/run/secrets/drive-reader.json'
npm run check-drive
npm start
```

The server listens on 127.0.0.1 port 8080 by default. Set `HOST=0.0.0.0` for a container behind HTTPS. Set `PORT` if required. The check reads folder metadata only. The Docker image includes the production server and public assets. It excludes samples and credentials. Do not expose the Pixel's LAN server to the internet.

## Deploy the Firebase version

Use this option for steps 4 and 5 above. One second-generation HTTPS function serves both the guest page and the pickup API. The originals stay in Drive. Use Node 24, the Firebase CLI and a Firebase project with billing enabled. Check the selected Google account and project before deploying. Set a monthly spend cap for Cloud Run Functions and an all-services budget alert. Caps can lag behind usage and other services can incur charges.

From `guest/`, create `functions/.env.PROJECT_ID` with the actual project ID in the filename. Both values below identify resources. The runtime uses the attached service account directly, so no private key file is needed.

```sh
PHOTOBOOTH_ROOT_ID=REPLACE_WITH_DRIVE_ROOT_ID
PHOTOBOOTH_DRIVE_READER=REPLACE_WITH_SERVICE_ACCOUNT_EMAIL
```

```sh
npm ci
npm test
npm ci --prefix functions
npm test --prefix functions
firebase deploy --only functions:guestPickup --project PROJECT_ID
```

The predeploy script stages the handler and four production assets in the generated `functions/runtime/` directory. The function scales to zero, with a maximum of two instances. In Google Cloud Console, open Cloud Run and copy the **guestpickup** service's HTTPS `run.app` origin for the tablet. The CLI's `cloudfunctions.net/guestPickup` URL contains a path and will fail the app's origin check. Do not append `/p` or the session key. Open `/p` with a test QR and compare downloaded files to the originals. Verify anonymous requests to `/api/set` and `/api/photos/0` get a 404. Rehearse with the largest edited JPEG the camera produces. [Firebase lists a 10 MB limit for each streaming response](https://firebase.google.com/docs/functions/quotas), which applies per file.

To move from a sample to the Pixel or change Drive owners, give the same reader Viewer access to the new **Photobooth** folder and set `PHOTOBOOTH_ROOT_ID` to its ID. To keep outstanding links working, set the optional Firebase parameter `PHOTOBOOTH_PREVIOUS_ROOT_ID` to the old ID before redeploying. Both roots must remain private. Once the old links expire, clear that parameter, redeploy and remove the old folder's reader permission. Each QR still authorizes only its own session.

## What the QR unlocks

The Pixel freezes the kept photo IDs, delivery mode, expiry and a random 192-bit key. The queue intersects that selection with completed Drive uploads in capture order. A failed deletion cannot reintroduce a discarded photo. A partial set shows the actual count. An empty private set never gets a QR.

The Pixel persists a [pre-generated Drive ID](https://developers.google.com/workspace/drive/api/guides/create-file#use_pre-generated_ids_to_upload_files) before creating a private `pickup.json` in the session folder. A duplicate create must match the existing folder, file type, expiry, digest and ordered IDs. A failed private share never switches to a public folder.

The QR contains `https://your-site/p#LIST_ID.SECRET`. Anyone with that link can read the set until expiry. The browser sends the two parts in a same-origin bearer header. The server validates the list, parent folder, digest, time and requested JPEG membership. It streams original bytes from Drive. No extra image store or guest login is needed.

| Request | Response |
| --- | --- |
| GET /api/set | Count, expiry and unique ordered filenames |
| GET /api/photos/0 | First JPEG. Each subsequent position increments by one. |
| Invalid or expired | 404 for unavailable or 410 for expired |
| Temporary failure | 503 or 429. Retry missing photos. |

Expiry prevents new reads. It cannot recall files already loaded. Deleting the list revokes future access without deleting any JPEGs. Do not share or log QR screenshots from real sessions.

## Camera rehearsal

Build a separate **Booth Pickup Test** app with the guest origin preset. Replace the example host with your deployed HTTPS hostname, without a path or trailing slash.

```sh
./gradlew -PpickupTest -PpickupOrigin=https://photos.example.com :app:assembleDebug
```

Only this debug variant reads the build option. An explicit value saved in **Admin → Guest downloads** takes priority, including when the operator has turned private pickup off. Check **Use the private guest page** and the exact origin before taking photos. Never put client credentials in Gradle options.

1. On the Pixel, open the test app and use the booth QR control to set its password. On the same Wi-Fi, open the booth address on the tablet and compare the certificate fingerprint with the phone.
2. On the operator's device open `/admin`, enter the device client's ID and secret once, then choose **Connect Google Drive**. Approve the displayed code at [Google device sign-in](https://www.google.com/device) using the test account. Verify **Check folder** opens the configured Drive root. Each new installation needs its own authorization. See [Google Drive setup](../PHOTOBOOTH.md#google-drive-auth-admin-page).
3. Use the controller to take four pictures and end the session. Scan the QR from a separate phone. Start a one-photo session and make sure the first link still loads four pictures. Restart the camera and check **Recover a guest link** for both sets.

For an emulator, use a simulated camera and forward a loopback port with ADB. The optional `BoothEmulatorSetupTest` prepares the HTTPS server for a controller test. It runs only on a `ranchu` emulator with the `.pickup` package and the instrumentation argument `-e boothRehearsal setup`. Supply a random password of at least 24 characters via the app's private `no_backup/rehearsal-password` file. The test removes that input, leaves existing passwords unchanged and exports the public TLS certificate to `cache/booth.cer`. Trust that certificate for this test connection only. Keep Google credentials outside the repository and use the normal admin login.

## Wedding rehearsal and recovery

- Capture five shots, delete one, select a frame or filter and end the session. Check the QR shows four and the Drive folder stays restricted. Test portrait, landscape and framed shots.
- Scan on two phones, including one on cellular. Start a new session before saving. Check both phones show the first group's four edited pictures, without the deleted shot. Ask a first-time guest to find them in Photos or Gallery without coaching.
- Try one and seven photos, a cancelled iPhone menu and denied Android downloads. Record taps, time to ready, device, browser and destination.
- Interrupt the Pixel's network during upload and restart the app. After reconnection check **Admin → Guest downloads → Recover a guest link**. Match the time and photo count with the group before sharing. If an upload permanently fails, retrieve the kept originals on the Pixel.
- If the guest service is unavailable, turn off private pickup and save to use the existing anyone-with-link Drive folder QR for future sessions. Previously queued sessions keep their original mode. For a missed private set, the host can recover and share only its kept pictures.

The Android 15 Pixel 7 emulator passed the controller API rehearsal with a simulated camera, real Google authorization, Drive uploads and live Firebase downloads. Four photos and then one photo downloaded in capture order and matched the originals byte for byte. The first QR and the earlier sample link still worked. Missing keys, mixed session keys and out-of-range requests failed. Both sessions appeared in recovery after a restart. The physical Pixel, Samsung tablet, full-size wedding photos and updated iPhone guide still need a venue rehearsal.
