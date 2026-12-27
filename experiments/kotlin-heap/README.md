# Kotlin heap by class

`kheap.py` says what a running Kotlin/Native program on macOS keeps in its Kotlin heap: how many objects of each class, how many bytes, and how full the allocator's pages are. `footprint` and `vmmap` give the heap only as one number, and `heap` and `malloc_history` do not see it, because the Kotlin runtime maps its memory itself.

The program is started with a small library, which writes the heap to a folder when the program receives `SIGUSR1`. No debugger is attached: on a Mac with developer mode off, `lldb` asks for a password on the screen and waits.

```
clang -O1 -dynamiclib -o kheap.dylib kheap.c
DYLD_INSERT_LIBRARIES=$PWD/kheap.dylib KHEAP_OUT=$PWD/run <program> &
uv run kheap.py take <pid> $PWD/run
uv run kheap.py show run.1
uv run kheap.py diff run.1 run.2
```

- **Kotlin version:** the page layouts are those of Kotlin 2.4.10's allocator. Check them when Kotlin moves. `uv run kheap.py test` checks the reader against pages it builds itself, so it does not notice such a change.
- **Tried on:** a Kotlin/Native test program (86,000 objects of 87 classes, 0.2 s to write). Ember has not been measured with it yet.
