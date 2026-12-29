// Package crash remembers why the engine crashed, until the app is opened again. A crash of Go ends
// the whole app, and Android only keeps the reason for a few minutes.
package crash

import (
	"os"
	"regexp"
	"runtime/debug"
	"strings"
	"time"
)

const (
	maxRead   = 64 << 10 // The reason and the goroutine at fault are at the start.
	maxReason = 160
	maxFrames = 12
	keep      = 14 * 24 * time.Hour
)

// Watch records the next crash in the file. It returns a summary of the last one, for two weeks.
func Watch(path string, now time.Time) string {
	if path == "" {
		return ""
	}
	last := path + ".last"
	if text := read(path); text != "" {
		_ = os.Rename(path, last) // Keeps the time of the crash.
	}
	if file, err := os.OpenFile(path, os.O_CREATE|os.O_WRONLY|os.O_TRUNC, 0o600); err == nil {
		_ = debug.SetCrashOutput(file, debug.CrashOptions{})
		_ = file.Close() // Go has its own copy.
	}
	info, err := os.Stat(last)
	if err != nil {
		return ""
	}
	if now.Sub(info.ModTime()) > keep {
		_ = os.Remove(last)
		return ""
	}
	return info.ModTime().UTC().Format("2006-01-02 15:04:05") + " UTC, " + Summary(read(last))
}

func read(path string) string {
	file, err := os.Open(path)
	if err != nil {
		return ""
	}
	defer file.Close()
	text := make([]byte, maxRead)
	n, _ := file.Read(text)
	return string(text[:n])
}

// secret matches addresses, keys and numbers. The log must never contain any.
var secret = regexp.MustCompile(`[0-9A-Za-z+/]{40,}=*|[0-9A-Fa-f]*[:.][0-9A-Fa-f:.]*[0-9A-Fa-f]+(:\d+)?|0x[0-9a-f]+|\d{4,}`)

// Summary is the reason and the functions of the goroutine that crashed, in one line.
func Summary(text string) string {
	reason, frames := "", []string(nil)
	started := false
	for _, line := range strings.Split(text, "\n") {
		line = strings.TrimRight(line, "\r")
		switch {
		case reason == "" && (strings.HasPrefix(line, "panic: ") || strings.HasPrefix(line, "fatal error: ") ||
			strings.HasPrefix(line, "runtime: ") || strings.HasPrefix(line, "SIG")):
			reason = secret.ReplaceAllString(line, "…")
			if cut := []rune(reason); len(cut) > maxReason {
				reason = string(cut[:maxReason]) + "…"
			}
		case strings.HasPrefix(line, "goroutine "):
			if len(frames) > 0 {
				return finish(reason, frames)
			}
			started = true
		case started && line != "" && !strings.HasPrefix(line, "\t") && len(frames) < maxFrames:
			frames = append(frames, function(line))
		}
	}
	return finish(reason, frames)
}

// function is the name without the values that it was called with.
func function(line string) string {
	line = strings.TrimPrefix(line, "created by ")
	line, _, _ = strings.Cut(line, " in goroutine ")
	if strings.HasSuffix(line, ")") {
		line = line[:strings.LastIndex(line, "(")]
	}
	return line[strings.LastIndex(line, "/")+1:]
}

func finish(reason string, frames []string) string {
	if reason == "" {
		reason = "unknown reason"
	}
	if len(frames) == 0 {
		return reason
	}
	return reason + " in " + strings.Join(frames, " < ")
}
