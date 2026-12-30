# LoungeCast

Casts an Android phone's screen and sound to an LG webOS TV over your own Wi-Fi. It doesn't use Miracast: the phone serves the stream and opens it in the TV's web browser.

## Build it on GitHub

1. Make a new private repo and upload everything in this folder.
2. If the web uploader skips the hidden `.github` folder, choose **Add file > Create new file**, name it `.github/workflows/build.yml`, and paste in the contents of the separate `build.yml`.
3. When the run under **Actions** goes green, open **Releases** on the repo page and download `LoungeCast.apk`.

Every build is signed with the key in `app/personal.keystore`, so new versions install over old ones. Keep the repo private.

## Use it

1. Turn the TV on, with the phone on the same network. The app finds the TV.
2. Tap **Cast screen** and accept Android's screen capture prompt.
3. The first time only, choose **Allow** on the TV.
4. When the picture appears, press **OK** on the TV remote for full screen and sound.

There is also a Quick Settings tile that starts and stops casting to the last TV.

## If something's wrong

| Problem | Try |
|---|---|
| Black or freezing picture on the TV | Set Method to **Pictures**. You can switch while casting. |
| Stutter | Set Quality to **720p**, or put the phone on 5 GHz Wi-Fi |
| TV not found | Turn off any VPN, turn off guest or isolated Wi-Fi, or enter the TV's address |
| TV doesn't open the page | Type the address shown in the app into the TV's web browser |
| One app shows black | It blocks screen capture (Netflix, Disney+, banking apps). Use that app's own cast button. |
| No sound from one app | That app doesn't allow its sound to be captured |

Needs Android 10 or later.
