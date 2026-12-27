# Mission: test Clinora (offline medical assistant)
Use only test data. Tools: screen.py, adb input, type.py, sleep. Save a numbered screenshot after every step in results/<persona>/.
Model replies are slow on an emulator: wait with sleep and re-check for up to 30 minutes.

1. The folder picker opens by itself (no chat screen yet). Choose Download/models and allow access (main 4-bit .gguf + 8-bit mmproj).
2. The app checks the files by itself. If it does not load automatically, tap the model file. Confirm "Loaded:".
3. Send a short question with the round upward-arrow button at the bottom right of the input box and confirm an answer.
4. Tap "+", "Image or document", attach Download/note.txt, ask for a summary.
5. Tap "+", "Camera", take a photo, confirm it is attached, ask what it shows.
6. If Download contains an X-ray image, attach it and confirm "Findings" and "Impression".
7. Tap "Download PDF", save, confirm no error.
8. Open the menu (two lines, top left). "New chat" is at the top and "Unload model" is centred below it. Rename the chat from the list, tap "New chat", send a message, reopen the first chat, then tap "Unload model".

End with results/<persona>/report.md: PASS, FAIL or NOT RUN for each step, with the screenshot number. Never report PASS for a step you did not see.
