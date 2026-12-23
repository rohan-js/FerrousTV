//! Thin Direct JNI bridge exposing `libferroustv_core.so` to Android TV Kotlin code.
//!
//! Exports only the minimal control-plane surface:
//! - [`Java_dev_ferroustv_app_bridge_NativeEngine_nativeInit`]
//! - [`Java_dev_ferroustv_app_bridge_NativeEngine_nativeSendCommand`]
//! - [`Java_dev_ferroustv_app_bridge_NativeEngine_nativeCancelUpload`]
//! - [`Java_dev_ferroustv_app_bridge_NativeEngine_nativeDrainEvents`]
//! - [`Java_dev_ferroustv_app_bridge_NativeEngine_nativeShutdown`]
//!
//! Commands and events cross the boundary via direct `java.nio.ByteBuffer` slices
//! to eliminate extra JNI array copies and GC pressure on low-RAM TV devices.

use std::sync::{Arc, Condvar, Mutex, OnceLock};
use std::thread::{self, JoinHandle};

use android_logger::Config as AndroidLoggerConfig;
use jni::objects::{GlobalRef, JByteBuffer, JObject, JString, JValue};
use jni::sys::{jboolean, jbyteArray, jint, JNI_FALSE, JNI_TRUE};
use jni::{JNIEnv, JavaVM};
use log::LevelFilter;
use zeroize::Zeroize;

use ferroustv_core::backend::{
    Backend, BackendConfig, UploadGate, Waker, DEFAULT_SHUTDOWN_DEADLINE,
};
use ferroustv_core::wire::{decode_command, encode_event_batch, Event, MAX_FRAME_BYTES, SCHEMA_HASH};

/// Coalesced wake/shutdown signal from Tokio worker threads to the dedicated JNI sender thread.
struct WakeState {
    pending: bool,
    shutdown: bool,
}

struct WakeSignal {
    state: Mutex<WakeState>,
    cv: Condvar,
}

impl WakeSignal {
    fn new() -> Self {
        Self {
            state: Mutex::new(WakeState {
                pending: false,
                shutdown: false,
            }),
            cv: Condvar::new(),
        }
    }

    fn notify(&self) {
        if let Ok(mut guard) = self.state.lock() {
            guard.pending = true;
            self.cv.notify_one();
        }
    }

    fn request_shutdown(&self) {
        if let Ok(mut guard) = self.state.lock() {
            guard.shutdown = true;
            self.cv.notify_one();
        }
    }
}

/// Cached JVM + backend state guarded cleanly so startup wakes never race `BRIDGE` init.
struct BridgeState {
    backend: Backend,
    cancel_upload: UploadGate,
    wake_signal: Arc<WakeSignal>,
    sender_thread: Option<JoinHandle<()>>,
    shutting_down: bool,
}

static BRIDGE: OnceLock<Mutex<Option<BridgeState>>> = OnceLock::new();

#[inline]
fn bridge() -> &'static Mutex<Option<BridgeState>> {
    BRIDGE.get_or_init(|| Mutex::new(None))
}

/// Non-blocking waker that signals the dedicated JNI event-sender thread.
///
/// Tokio's 2 worker threads never call `attach_current_thread()` directly.
struct JniWaker {
    signal: Arc<WakeSignal>,
}

impl Waker for JniWaker {
    fn wake(&self) {
        self.signal.notify();
    }
}

fn spawn_event_sender(
    jvm: JavaVM,
    callback: GlobalRef,
    signal: Arc<WakeSignal>,
) -> std::io::Result<JoinHandle<()>> {
    thread::Builder::new()
        .name("ferroustv-jni-events".to_owned())
        .spawn(move || {
            let mut env = match jvm.attach_current_thread() {
                Ok(env) => env,
                Err(err) => {
                    log::error!("failed to attach native event thread to JVM: {err}");
                    return;
                }
            };

            loop {
                let shutting_down = {
                    let mut guard = match signal.state.lock() {
                        Ok(g) => g,
                        Err(poisoned) => poisoned.into_inner(),
                    };
                    while !guard.pending && !guard.shutdown {
                        guard = match signal.cv.wait(guard) {
                            Ok(g) => g,
                            Err(poisoned) => poisoned.into_inner(),
                        };
                    }
                    let shutdown = guard.shutdown;
                    guard.pending = false;
                    shutdown
                };

                let events = match bridge().lock() {
                    Ok(guard) => guard
                        .as_ref()
                        .map(|state| state.backend.drain_events())
                        .unwrap_or_default(),
                    Err(poisoned) => poisoned
                        .into_inner()
                        .as_ref()
                        .map(|state| state.backend.drain_events())
                        .unwrap_or_default(),
                };

                if !events.is_empty() {
                    emit_events_with_env(&mut env, &callback, &events);
                }

                if shutting_down {
                    break;
                }
            }
        })
}

fn emit_events_with_env(env: &mut JNIEnv<'_>, callback: &GlobalRef, events: &[Event]) {
    let mut payload = match encode_event_batch(0, 0, events) {
        Ok(bytes) => bytes,
        Err(err) => {
            log::error!("failed to encode event batch: {err}");
            return;
        }
    };
    if payload.is_empty() {
        return;
    }

    let frame_res = env.with_local_frame(8, |env| -> jni::errors::Result<()> {
        match env.byte_array_from_slice(&payload) {
            Ok(array) => {
                let call = env.call_method(
                    callback.as_obj(),
                    "onNativeEvents",
                    "([B)V",
                    &[JValue::Object(&array)],
                );
                if let Err(err) = call {
                    log::error!("onNativeEvents invocation failed: {err}");
                    let _ = env.exception_clear();
                }
            }
            Err(err) => {
                log::error!("failed to allocate byte array for events: {err}");
            }
        }
        Ok(())
    });
    if let Err(err) = frame_res {
        log::error!("JNI local frame failed while emitting events: {err}");
    }

    payload.zeroize();
}

/// Attaches the current native thread to the JVM, encodes events into a managed
/// JVM `byte[]`, and invokes `onNativeEvents([B)V` on `callback`.
pub fn emit_events_to_kotlin(jvm: &JavaVM, callback: &GlobalRef, events: &[Event]) {
    let mut env = match jvm.attach_current_thread() {
        Ok(env) => env,
        Err(err) => {
            log::error!("failed to attach native thread to JVM: {err}");
            return;
        }
    };

    emit_events_with_env(&mut env, callback, events);
}

/// Installs a SIGSYS compatibility trap for `SYS_futex_time64` (syscall 422) on
/// 32-bit ARM Android 8–10 (API 26–29), whose seccomp allowlist rejects syscall 422.
/// Returning `-ENOSYS` makes Rust's `std` / futex layer fall back cleanly to `SYS_futex` (240).
#[cfg(all(target_os = "android", target_arch = "arm"))]
fn install_futex_time64_compat() {
    use std::sync::Once;
    use std::sync::atomic::{AtomicI32, AtomicUsize, Ordering};

    const SYS_FUTEX_TIME64: libc::c_ulong = 422;
    static INSTALL: Once = Once::new();
    static PREV_SIGSYS: AtomicUsize = AtomicUsize::new(0);
    static PREV_SIGFLAGS: AtomicI32 = AtomicI32::new(0);

    extern "C" fn handle_sigsys(
        sig: libc::c_int,
        info: *mut libc::siginfo_t,
        ucontext: *mut libc::c_void,
    ) {
        if !ucontext.is_null() {
            unsafe {
                let uc = &mut *(ucontext as *mut libc::ucontext_t);
                if uc.uc_mcontext.arm_r7 == SYS_FUTEX_TIME64 {
                    uc.uc_mcontext.arm_r0 = (-libc::ENOSYS) as libc::c_ulong;
                    return;
                }
            }
        }

        let prev = PREV_SIGSYS.load(Ordering::Acquire);
        if prev == libc::SIG_DFL || prev == libc::SIG_IGN || prev == 0 {
            unsafe {
                libc::signal(sig, libc::SIG_DFL);
                libc::raise(sig);
            }
            return;
        }
        let prev_flags = PREV_SIGFLAGS.load(Ordering::Acquire);
        unsafe {
            if (prev_flags & libc::SA_SIGINFO) != 0 {
                let f: extern "C" fn(libc::c_int, *mut libc::siginfo_t, *mut libc::c_void) =
                    std::mem::transmute(prev);
                f(sig, info, ucontext);
            } else {
                let f: extern "C" fn(libc::c_int) = std::mem::transmute(prev);
                f(sig);
            }
        }
    }

    INSTALL.call_once(|| unsafe {
        let mut sa: libc::sigaction = std::mem::zeroed();
        let mut old: libc::sigaction = std::mem::zeroed();
        sa.sa_sigaction = handle_sigsys as *const () as usize;
        sa.sa_flags = libc::SA_SIGINFO | libc::SA_RESTART;
        libc::sigemptyset(&mut sa.sa_mask);
        if libc::sigaction(libc::SIGSYS, &sa, &mut old) == 0 {
            PREV_SIGFLAGS.store(old.sa_flags, Ordering::Release);
            PREV_SIGSYS.store(old.sa_sigaction, Ordering::Release);
        }
    });
}

#[cfg(not(all(target_os = "android", target_arch = "arm")))]
#[inline]
fn install_futex_time64_compat() {}

/// Initializes logging, verifies wire `SCHEMA_HASH`, caches `JavaVM` + callback target,
/// and spawns the dedicated FerrousTV backend runtime and JNI event-sender thread.
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_ferroustv_app_bridge_NativeEngine_nativeInit<'local>(
    mut env: JNIEnv<'local>,
    this: JObject<'local>,
    schema_hash: jint,
    data_dir: JString<'local>,
    device_model: JString<'local>,
    low_ram: jboolean,
) -> jboolean {
    let res = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        install_futex_time64_compat();

        // Default to PII-safe Info level logging for release/production TV builds.
        android_logger::init_once(
            AndroidLoggerConfig::default()
                .with_max_level(LevelFilter::Info)
                .with_tag("FerrousTVCore"),
        );

        if (schema_hash as u32) != SCHEMA_HASH {
            log::error!(
                "wire schema hash mismatch: kotlin={:#x}, rust={:#x}",
                schema_hash as u32,
                SCHEMA_HASH
            );
            return JNI_FALSE;
        }

        let mut guard = match bridge().lock() {
            Ok(g) => g,
            Err(poisoned) => poisoned.into_inner(),
        };

        if guard.is_some() {
            log::info!("FerrousTV native engine already initialized");
            return JNI_TRUE;
        }

        let jvm = match env.get_java_vm() {
            Ok(jvm) => jvm,
            Err(err) => {
                log::error!("failed to capture JavaVM: {err}");
                return JNI_FALSE;
            }
        };

        let callback = match env.new_global_ref(this) {
            Ok(gref) => gref,
            Err(err) => {
                log::error!("failed to create GlobalRef for NativeEngine callback: {err}");
                return JNI_FALSE;
            }
        };

        let data_dir_str: String = match env.get_string(&data_dir) {
            Ok(s) => s.into(),
            Err(err) => {
                log::error!("failed to read data_dir string: {err}");
                return JNI_FALSE;
            }
        };
        let model_str: String = env
            .get_string(&device_model)
            .map(Into::into)
            .unwrap_or_else(|_| "Android TV".to_owned());

        let config = BackendConfig {
            data_dir: data_dir_str,
            device_model: model_str,
            low_ram: low_ram != JNI_FALSE,
            experimental_group_calls: false,
        };

        let wake_signal = Arc::new(WakeSignal::new());
        let sender_thread = match spawn_event_sender(jvm, callback, Arc::clone(&wake_signal)) {
            Ok(handle) => handle,
            Err(err) => {
                log::error!("failed to spawn JNI event sender thread: {err}");
                return JNI_FALSE;
            }
        };

        let waker: Arc<dyn Waker> = Arc::new(JniWaker {
            signal: Arc::clone(&wake_signal),
        });

        let backend = match Backend::spawn(config, waker) {
            Ok(backend) => backend,
            Err(err) => {
                wake_signal.request_shutdown();
                let _ = sender_thread.join();
                log::error!("failed to spawn FerrousTV backend runtime: {err}");
                return JNI_FALSE;
            }
        };

        let cancel_upload = backend.cancel_upload_gate();
        *guard = Some(BridgeState {
            backend,
            cancel_upload,
            wake_signal: Arc::clone(&wake_signal),
            sender_thread: Some(sender_thread),
            shutting_down: false,
        });
        drop(guard);

        // Flush any event (such as Event::Ready) emitted before the slot was published.
        wake_signal.notify();

        log::info!("FerrousTV native engine initialized successfully");
        JNI_TRUE
    }));
    res.unwrap_or_else(|_| {
        log::error!("panic caught in nativeInit");
        JNI_FALSE
    })
}

/// Reads a direct `ByteBuffer` with zero copies, decodes the control-plane `Command`,
/// and dispatches it to the backend worker.
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_ferroustv_app_bridge_NativeEngine_nativeSendCommand<'local>(
    env: JNIEnv<'local>,
    _this: JObject<'local>,
    buffer: JByteBuffer<'local>,
) -> jboolean {
    let res = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        let ptr = match env.get_direct_buffer_address(&buffer) {
            Ok(ptr) => ptr,
            Err(err) => {
                log::error!("nativeSendCommand expected direct ByteBuffer: {err}");
                return JNI_FALSE;
            }
        };

        let len = match env.get_direct_buffer_capacity(&buffer) {
            Ok(cap) => cap,
            Err(err) => {
                log::error!("failed to read ByteBuffer capacity: {err}");
                return JNI_FALSE;
            }
        };

        if ptr.is_null() || len == 0 || len > MAX_FRAME_BYTES || len > isize::MAX as usize {
            log::warn!(
                "nativeSendCommand rejected invalid ByteBuffer (null={}, len={len})",
                ptr.is_null()
            );
            return JNI_FALSE;
        }

        // SAFETY: Caller supplies a non-null direct ByteBuffer with bounded capacity
        // `len` readable for the duration of this synchronous JNI call.
        let bytes = unsafe { std::slice::from_raw_parts(ptr, len) };

        let cmd = match decode_command(bytes) {
            Ok((_header, cmd)) => cmd,
            Err(err) => {
                log::warn!("failed to decode command frame ({len} bytes): {err}");
                return JNI_FALSE;
            }
        };

        let guard = match bridge().lock() {
            Ok(g) => g,
            Err(poisoned) => poisoned.into_inner(),
        };
        let Some(state) = guard.as_ref() else {
            log::error!("nativeSendCommand called before nativeInit");
            return JNI_FALSE;
        };
        if state.shutting_down {
            log::debug!("nativeSendCommand ignored while engine is shutting down");
            return JNI_FALSE;
        }

        match state.backend.try_send(cmd) {
            Ok(()) => JNI_TRUE,
            Err(err) => {
                log::warn!("failed to enqueue command: {err}");
                JNI_FALSE
            }
        }
    }));
    res.unwrap_or_else(|_| {
        log::error!("panic caught in nativeSendCommand");
        JNI_FALSE
    })
}

/// Flips the `AtomicU8` upload cancellation gate directly, bypassing the command queue.
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_ferroustv_app_bridge_NativeEngine_nativeCancelUpload<'local>(
    _env: JNIEnv<'local>,
    _this: JObject<'local>,
) {
    let _ = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        let guard = match bridge().lock() {
            Ok(g) => g,
            Err(poisoned) => poisoned.into_inner(),
        };
        if let Some(state) = guard.as_ref() {
            state.cancel_upload.cancel();
        }
    }));
}

/// Drains queued backend events and returns them as an encoded batch `byte[]`,
/// or `null` if no events are waiting or the engine is not initialized.
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_ferroustv_app_bridge_NativeEngine_nativeDrainEvents<'local>(
    env: JNIEnv<'local>,
    _this: JObject<'local>,
) -> jbyteArray {
    let res = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        let events = match bridge().lock() {
            Ok(guard) => guard
                .as_ref()
                .map(|state| state.backend.drain_events())
                .unwrap_or_default(),
            Err(poisoned) => poisoned
                .into_inner()
                .as_ref()
                .map(|state| state.backend.drain_events())
                .unwrap_or_default(),
        };

        if events.is_empty() {
            return std::ptr::null_mut();
        }

        let mut payload = match encode_event_batch(0, 0, &events) {
            Ok(bytes) => bytes,
            Err(err) => {
                log::error!("failed to encode drained event batch: {err}");
                return std::ptr::null_mut();
            }
        };

        let arr = match env.byte_array_from_slice(&payload) {
            Ok(arr) => arr.into_raw(),
            Err(err) => {
                log::error!("failed to allocate byte array for drained events: {err}");
                payload.zeroize();
                return std::ptr::null_mut();
            }
        };

        payload.zeroize();
        arr
    }));
    res.unwrap_or_else(|_| {
        log::error!("panic caught in nativeDrainEvents");
        std::ptr::null_mut()
    })
}

/// Gracefully shuts down the backend runtime and dedicated JNI event-sender thread.
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_ferroustv_app_bridge_NativeEngine_nativeShutdown<'local>(
    _env: JNIEnv<'local>,
    _this: JObject<'local>,
) {
    let _ = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        let (wake_signal, sender_handle) = {
            let mut guard = match bridge().lock() {
                Ok(g) => g,
                Err(poisoned) => poisoned.into_inner(),
            };
            let Some(state) = guard.as_mut() else {
                return;
            };
            if state.shutting_down {
                return;
            }
            state.shutting_down = true;
            let _ = state.backend.try_send(ferroustv_core::wire::Command::Shutdown);
            (Arc::clone(&state.wake_signal), state.sender_thread.take())
        };

        // Signal shutdown and join sender_thread WITHOUT holding bridge() mutex so
        // the sender thread can lock bridge() and drain final queued events before
        // BRIDGE is cleared to None.
        wake_signal.request_shutdown();
        if let Some(handle) = sender_handle {
            let _ = handle.join();
        }

        let taken = match bridge().lock() {
            Ok(mut guard) => guard.take(),
            Err(poisoned) => poisoned.into_inner().take(),
        };

        if let Some(state) = taken {
            let _ = state.backend.shutdown(DEFAULT_SHUTDOWN_DEADLINE);
        }
        log::info!("FerrousTV native engine shut down cleanly");
    }));
}
