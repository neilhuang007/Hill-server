package main

import (
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"syscall"
)

func launch() error {
	executable, err := os.Executable()
	if err != nil {
		return err
	}
	resources := filepath.Join(filepath.Dir(executable), "..", "Resources")
	java := filepath.Join(resources, "java", runtime.GOARCH+".jre", "Contents", "Home", "bin", "java")
	jar := filepath.Join(resources, "HillMinecraft.jar")
	return syscall.Exec(java, []string{java, "-Xdock:name=Hill Minecraft", "-jar", jar}, os.Environ())
}

func main() {
	if err := launch(); err != nil {
		fmt.Fprintln(os.Stderr, err)
		exec.Command("/usr/bin/osascript", "-e", `on run argv
display alert "Hill Minecraft could not open" message (item 1 of argv)
end run`, err.Error()).Run()
		os.Exit(1)
	}
}
