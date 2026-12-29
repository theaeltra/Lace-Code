# Releasing

A release is made only when the owner asks for it.

## Before

1. The lists under "Waiting for phone test" in `docs/PROGRESS.md` are done, or the release notes name what was not tested.
2. `main` is green in CI, and that build was installed over the previous one on a phone.
3. `node tools/licenses.mjs` was run when Rust packages changed. CI checks the list.
4. `docs/GUIDE.md`, `README.md`, and the guide for extensions match the app.
5. The folder `~/lace-signing` has a backup outside the phone. Without that key no update can be installed over an existing app.

## Make it

```sh
git tag v0.1.0
git push origin v0.1.0
```

The tag starts the build workflow. The version name is the tag without `v`. The version code is the number of the run, so it always grows. The host has the same version as the app.

When the run is green:

```sh
gh run download <run id> --name lace-code-apk --dir ~/lace-code-apk
mv ~/lace-code-apk/app-release.apk ~/lace-code-apk/lace-code-0.1.0.apk
sha256sum ~/lace-code-apk/lace-code-0.1.0.apk
gh release create v0.1.0 ~/lace-code-apk/lace-code-0.1.0.apk --title "Lace Code 0.1.0" --notes-file notes.md --draft
```

The notes say what is new, what does not work, the oldest Android and Termux versions, and the SHA-256 of the APK. Publish the draft after a last look.

## After

- Install the published file on a phone that has the version before it. Text, settings, and trusted folders are still there.
- Write the version into the status line of `README.md` and into `docs/PROGRESS.md`.

A broken release is not replaced. Make a new one with a higher number, because phones do not install a lower version code.
