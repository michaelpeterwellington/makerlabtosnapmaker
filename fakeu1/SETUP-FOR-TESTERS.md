# Fake Snapmaker U1 for testing U1 Bridge

A pretend U1 printer that runs on a computer. U1 Bridge talks to it exactly as it would to the
real printer: it reads the four "loaded" spools, uploads the sliced file and starts the print.
Nothing moves or heats; a "print" is just a two-minute timer.

You don't need it to try slicing: the app slices without any printer. You need it to test
**Send to printer** and **Start print**.

## 1. Run it on a computer (on the same Wi-Fi as your phone)

**With Python 3.10+** (Mac, Windows or Linux), in this folder:

```
python3 -m pip install -r requirements.txt
python3 -m uvicorn fakeu1:app --host 0.0.0.0 --port 7125
```

(On Windows use `py` instead of `python3`.)

**Or with Docker:**

```
docker build -t fake-u1 .
docker run --rm -p 7125:7125 fake-u1
```

If your computer asks whether to allow incoming network connections for Python or Docker, say yes,
otherwise the phone can't reach it.

Check it's running: open <http://localhost:7125/> on the computer. That page shows the four spools
(you can change their colours and materials), the current "print", uploaded files and an event log
of everything the app did.

## 2. Find the computer's address

- **Mac:** System Settings → Wi-Fi → Details, or run `ipconfig getifaddr en0`
- **Windows:** run `ipconfig` and look for "IPv4 Address" under your Wi-Fi adapter
- **Linux:** `hostname -I`

It looks like `192.168.1.23`.

## 3. Point the app at it

In U1 Bridge → **Settings → Printer**:

- **Printer address:** the computer's address, e.g. `192.168.1.23`
- **Port:** `7125`
- **Moonraker API key:** leave empty

Tap **Test printer**, then open the **Printer** tab: it should say *Connected* and show the four
spools (Off-white, Red, Black, Dark green).

## 4. Try it

Open a `.3mf` (from MakerWorld in the app's Browse tab, or a downloaded file via **Share → U1
Bridge**), answer any colour questions, tap **Slice**, then **Send to printer** and **Start print**.
Watch the computer's page: the upload and the start request appear in the event log, and the print
runs for two minutes.

Tips:
- Change a spool's colour on the computer's page, then tap **refresh** in the app, to see how the
  app handles colours that are or aren't loaded.
- Keep the computer awake while testing; the phone must stay on the same Wi-Fi.
- This is only for a home network. Don't expose port 7125 to the internet.
