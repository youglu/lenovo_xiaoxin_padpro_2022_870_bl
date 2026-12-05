// touchgrab：外接触摸设备独占与原始事件转发小工具。
//
// 为什么需要它：
//   1. ZUI 电脑模式下 InputReader 会把外接触摸屏错误映射到内置屏，必须用
//      EVIOCGRAB 独占设备，让系统收不到任何事件，才能由转发服务统一注入；
//   2. Java 层无法调用带参数的 ioctl（该 ROM 仅有 2 参数的 Os.ioctlInt，
//      libcore.io.Linux 也没有 3 参数 ioctl），因此用 Go 写一个静态的
//      arm64 二进制专门完成 grab；
//   3. grab 是“独占”语义：只有持有 grab 的 fd 能收到事件。所以本工具同时
//      把读到的原始 input_event 流转发到 stdout，由 app_process 转发服务消费。
//
// 进程模型：
//   app_process 服务 --ProcessBuilder--> touchgrab <event-node>
//       父进程读子进程 stdout（二进制事件流），读 stderr（诊断信息）。
//
// 生命周期与 grab 释放：
//   - 父进程（Java 服务）退出/被杀时，prctl(PR_SET_PDEATHSIG, SIGKILL) 会让
//     内核自动杀掉本进程，fd 关闭即释放 grab，原生触摸立即恢复；
//   - 若父进程正常退出导致 stdout 管道断开，写入返回 EPIPE，本进程也会退出；
//   - 触摸设备被拔出时 read 返回错误，退出。
package main

import (
	"fmt"
	"os"
	"syscall"
)

const (
	// EVIOCGRAB = _IOW('E', 0x90, int)。
	// 计算：direction=W(1)<<30 | size(4)<<16 | 'E'(0x45)<<8 | 0x90 = 0x40044590。
	// 参数非 0 表示独占抓取，0 表示释放；这里通过 ioctl 第三参数传 1。
	eviocgrab = 0x40044590

	// prctl 选项 PR_SET_PDEATHSIG：父进程死亡时向本进程发送指定信号。
	prSetPdeathsig = 1

	// __NR_prctl（arm64 系统调用号）。Go 标准库 syscall 在 android 目标下
	// 没有导出 Prctl 封装，因此用 RawSyscall6 直接发起系统调用。
	sysPrctl = 167

	// struct input_event 在 64 位 ARM 上的长度：
	//   struct timeval { long tv_sec; long tv_usec; } = 16 字节
	//   __u16 type + __u16 code + __s32 value        = 8 字节
	// 合计 24 字节。转发服务按同样的记录长度解析，不能随意对齐/加字段。
	recSize = 24
)

func main() {
	if len(os.Args) < 2 {
		fmt.Fprintln(os.Stderr, "usage: touchgrab <event-node>")
		os.Exit(2)
	}

	// 父进程（Java 转发服务）死亡时自动收到 SIGKILL：
	// 这是保证“服务崩溃时不残留 grab 导致触摸永远失效”的关键机制。
	// RawSyscall6(trap, a1..a6)：a1=PR_SET_PDEATHSIG, a2=SIGKILL，其余为 0。
	syscall.RawSyscall6(sysPrctl, prSetPdeathsig, uintptr(syscall.SIGKILL), 0, 0, 0, 0)

	// 竞态兜底：设置 PDEATHSIG 之前父进程可能已经退出（此时 getppid()==1），
	// 直接退出，避免成为孤儿进程继续占有 grab。
	if os.Getppid() == 1 {
		os.Exit(3)
	}

	// 以只读方式打开 evdev 节点。root 权限由父进程（app_process, uid 0）继承。
	f, err := os.OpenFile(os.Args[1], os.O_RDONLY, 0)
	if err != nil {
		fmt.Fprintln(os.Stderr, "open:", err)
		os.Exit(4)
	}
	defer f.Close()

	// EVIOCGRAB：独占设备。成功后系统 InputReader 将收不到该设备的任何事件，
	// 从而阻断 PC 模式下错误的原生映射；只有本 fd 能读到事件。
	_, _, errno := syscall.Syscall(syscall.SYS_IOCTL, f.Fd(), eviocgrab, 1)
	if errno != 0 {
		fmt.Fprintln(os.Stderr, "EVIOCGRAB:", errno)
		os.Exit(5)
	}
	// 父进程的 stderr 泵会把这行写入 /data/local/tmp/touchfwd.log，便于确认抓取成功。
	fmt.Fprintln(os.Stderr, "GRABBED", os.Args[1])

	// 事件搬运循环：
	//   - 每次最多读 64 条记录（24*64=1536 字节），减少系统调用次数；
	//   - 读到的原始字节直接写 stdout，不做任何解析（解析在 Java 服务中完成），
	//     保证本工具足够小、行为单一；
	//   - stdout 是管道：若 Java 端退出，Write 会返回 EPIPE，立即退出并释放 grab。
	buf := make([]byte, recSize*64)
	for {
		n, rerr := f.Read(buf)
		if n > 0 {
			if _, werr := os.Stdout.Write(buf[:n]); werr != nil {
				break
			}
		}
		if rerr != nil {
			// 设备拔出/重枚举时返回 ENODEV 等错误；退出后由看门狗重启服务，
			// 服务会重新扫描 /dev/input 找到新节点。
			fmt.Fprintln(os.Stderr, "read:", rerr)
			break
		}
	}
}
