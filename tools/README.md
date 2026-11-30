# Tools

`pip install -r requirements.txt`

| Script | Use |
|---|---|
| `u1bridge_cli.py` | Does what the app does, from the command line: read spools → slice on the backend → answer questions (flags) → download → upload → start with `start_local_print`. Never starts without `--start --yes-the-bed-is-clear`. Used for end-to-end tests and arrival test P3. |
| `regress.py` | Slices every `.3mf` in a folder and reports ok / needs-input / failed. Run before deploying a new slicer version. |
| `heads.example.json` | Example printer state (white, red, black, dark green PLA) for slicing without a printer. |
