package main

import (
	"bytes"
	"encoding/binary"
	"image"
	"image/color"
	"image/png"
	"math"
)

// trayIcon draws the tray icon (a white play triangle on a blue circle) as a Windows .ico file.
func trayIcon() []byte {
	const size = 32
	img := image.NewRGBA(image.Rect(0, 0, size, size))
	blue := color.RGBA{0x4C, 0x8D, 0xFF, 0xFF}
	white := color.RGBA{0xFF, 0xFF, 0xFF, 0xFF}
	for y := 0; y < size; y++ {
		for x := 0; x < size; x++ {
			dx, dy := float64(x)-15.5, float64(y)-15.5
			if math.Hypot(dx, dy) <= 15.5 {
				img.Set(x, y, blue)
			}
			// Triangle pointing right: x from 12 to 23, narrowing towards the tip.
			if x >= 12 && x <= 23 {
				half := float64(23-x) * 0.55
				if math.Abs(float64(y)-15.5) <= half {
					img.Set(x, y, white)
				}
			}
		}
	}
	var picture bytes.Buffer
	_ = png.Encode(&picture, img)

	var ico bytes.Buffer
	write := func(v any) { _ = binary.Write(&ico, binary.LittleEndian, v) }
	write(uint16(0))                    // reserved
	write(uint16(1))                    // icon
	write(uint16(1))                    // one image
	write([]byte{size, size, 0, 0})     // width, height, no palette, reserved
	write(uint16(1))                    // planes
	write(uint16(32))                   // bits per pixel
	write(uint32(picture.Len()))        // image size
	write(uint32(6 + 16))               // image offset
	ico.Write(picture.Bytes())          // PNG inside an .ico works from Windows Vista on
	return ico.Bytes()
}
