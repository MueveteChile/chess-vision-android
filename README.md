# Chess Vision Android

Android app that detects moves on a physical chessboard using a UVC webcam (USB-C) and automatically plays them on Lichess.

## Features (WIP)
- UVC webcam capture via USB-C hub
- Automatic board calibration (OpenCV corner detection + manual fallback)
- Binary occupancy detection (empty/occupied) using absdiff + Canny edge fusion
- Lichess API integration (game streaming + auto move submission)
- Foreground service for background operation
- Support for any starting position (standard, from position, puzzles)

## Stack
- Kotlin / Android
- OpenCV Android SDK
- UVCCamera (saki4510t)
- OkHttp (Lichess API streaming)
- Kotlin Coroutines

## Status
🚧 Under development