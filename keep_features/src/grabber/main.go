// touchgrab: 独占( EVIOCGRAB )外接触摸设备并把原始 input_event 流转发到 stdout，
// 供 app_process 转发服务读取。进程退出/父进程死亡时内核自动释放 grab。
package main

import (
	"fmt"
	"os"
	"syscall"
)

const (
	eviocgrab      = 0x40044590
	prSetPdeathsig = 1
	sysPrctl       = 167 // __NR_prctl (arm64)
	recSize        = 24  // struct input_event on 64-bit arm
)

func main() {
	if len(os.Args) < 2 {
		fmt.Fprintln(os.Stderr, "usage: touchgrab <event-node>")
		os.Exit(2)
	}
	// 父进程（Java 服务）退出时自动收到 SIGKILL，fd 关闭即释放 grab
	syscall.RawSyscall6(sysPrctl, prSetPdeathsig, uintptr(syscall.SIGKILL), 0, 0, 0, 0)
	if os.Getppid() == 1 {
		os.Exit(3)
	}

	f, err := os.OpenFile(os.Args[1], os.O_RDONLY, 0)
	if err != nil {
		fmt.Fprintln(os.Stderr, "open:", err)
		os.Exit(4)
	}
	defer f.Close()

	_, _, errno := syscall.Syscall(syscall.SYS_IOCTL, f.Fd(), eviocgrab, 1)
	if errno != 0 {
		fmt.Fprintln(os.Stderr, "EVIOCGRAB:", errno)
		os.Exit(5)
	}
	fmt.Fprintln(os.Stderr, "GRABBED", os.Args[1])

	buf := make([]byte, recSize*64)
	for {
		n, rerr := f.Read(buf)
		if n > 0 {
			if _, werr := os.Stdout.Write(buf[:n]); werr != nil {
				break
			}
		}
		if rerr != nil {
			fmt.Fprintln(os.Stderr, "read:", rerr)
			break
		}
	}
}
