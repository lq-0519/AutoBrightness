package com.codex.autobrightness;

import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;
import android.os.RemoteException;
import android.util.Log;
import org.json.JSONObject;

/**
 * 在已经运行且拥有 CAR_POWER 权限的服务中订阅 F202 的车辆电源状态。
 * 不控制车机电源、不请求唤醒或延时关机，也不负责启动已停止的应用。
 */
final class VehiclePowerMonitor implements AutoCloseable {
    /** 关机准备已取消，可结束此前的休眠准备。 */
    static final int SHUTDOWN_CANCELLED = 0;
    /** 进入关机准备阶段，必须及时向车辆服务确认本应用处理完成。 */
    static final int SHUTDOWN_ENTER = 1;
    /** 进入休眠准备阶段，必须及时向车辆服务确认本应用处理完成。 */
    static final int SUSPEND_ENTER = 2;
    /** 车辆服务已退出深度休眠。此事件不附带关机处理令牌。 */
    static final int SUSPEND_EXIT = 3;

    /** 当前固件 ICar、ICarPower 及电源回调接口的描述符。 */
    private static final String CAR = "android.car.ICar";
    private static final String POWER = "android.car.hardware.power.ICarPower";
    private static final String EVENTS = "android.car.hardware.power.ICarPowerStateListener";
    /** 串行处理登记、令牌确认和注销，防止注销后再确认同一个令牌。 */
    private final Object lock = new Object();
    /** 状态回调只向已有控制线程派发任务，不执行耗时工作。 */
    private final Listener listener;
    /** 本次连接获取的车辆服务及电源接口。 */
    private IBinder root, power;
    /** 记录死亡监听、登记及关闭状态，确保部分连接失败时也能清理。 */
    private boolean rootLinked, powerLinked, registrationAttempted, registered, closed, disconnected;
    /** 车辆服务关闭时通知上层，不在本监听器内安排任何轮询。 */
    private final IBinder.DeathRecipient death = this::handleDeath;

    /** 仅处理车辆服务已经定义的一次性状态通知；忽略与现有亮度订阅重复的亮度通知。 */
    private final Binder events = new Binder() {
        @Override protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
            if (code == INTERFACE_TRANSACTION) {
                if (reply != null) reply.writeString(EVENTS);
                return true;
            }
            if (code != 1 && code != 2) return super.onTransact(code, data, reply, flags);
            try {
                data.enforceInterface(EVENTS);
                if (code == 1) {
                    int state = data.readInt();
                    int token = data.readInt();
                    handleState(state, token);
                } else {
                    data.readInt();
                }
            } catch (RuntimeException error) {
                reportError("车辆电源回调解析失败", error);
            }
            return true;
        }
    };

    /** 回调可能来自 Binder 线程，调用方应立即向现有工作线程派发，不阻塞车辆电源状态处理。 */
    interface Listener {
        /** 收到一次有效车辆电源状态变化。 */
        void onStateChanged(int state);
        /** 当前车辆服务连接已断开，由调用方决定是否重新连接。 */
        void onDisconnected();
        /** 记录一次处理异常，不需要调用方轮询。 */
        void onError(String message);
    }

    /** 每次连接使用独立的监听器实例，终止的实例不再复用。 */
    VehiclePowerMonitor(Listener listener) {
        this.listener = listener;
        events.attachInterface(null, EVENTS);
    }

    /** 仅在控制服务运行时登记车辆电源监听，且不访问任何电源控制接口。 */
    void connect() throws Exception {
        synchronized (lock) {
            if (closed || disconnected) throw new IllegalStateException("电源监听实例已关闭");
            if (registered) return;
            try {
                root = findCarService();
                root.linkToDeath(death, 0);
                rootLinked = true;
                power = call(root, CAR, 2, VehicleApi.object("serviceName", "power"),
                        p -> p.writeString("power"), Parcel::readStrongBinder);
                if (power == null) throw new IllegalStateException("车辆电源接口尚未启动");
                if (power != root) {
                    power.linkToDeath(death, 0);
                    powerLinked = true;
                }
                registrationAttempted = true;
                call(power, POWER, 1, VehicleApi.object("listener", events.toString()),
                        p -> p.writeStrongBinder(events), p -> null);
                registered = true;
            } catch (Exception error) {
                closeLocked();
                throw error;
            }
        }
    }

    /** 与已有车辆亮度适配器使用相同的已授权车辆服务入口，获取失败也保留诊断。 */
    private static IBinder findCarService() throws Exception {
        IBinder result = null;
        Throwable failure = null;
        JSONObject request = VehicleApi.object("name", "car_service");
        try {
            result = (IBinder) Class.forName("android.os.ServiceManager").getMethod("getService", String.class)
                    .invoke(null, "car_service");
            if (result == null) throw new IllegalStateException("车辆服务尚未启动");
            return result;
        } catch (Exception error) {
            failure = error;
            throw error;
        } finally {
            log("getService", request, result == null ? null : result.toString(), failure);
        }
    }

    /**
     * 先派发状态变化，再立即确认原厂附带的关机/休眠令牌。
     * 确认是正常监听协议的一部分，无论上层处理是否成功都不要阻止车机休眠。
     */
    private void handleState(int state, int token) {
        synchronized (lock) {
            if (closed || disconnected || !registered) return;
            if (state < SHUTDOWN_CANCELLED || state > SUSPEND_EXIT) {
                reportError("收到无法识别的车辆电源状态 " + state, null);
                return;
            }
            try {
                listener.onStateChanged(state);
            } catch (RuntimeException error) {
                reportError("车辆电源状态派发失败", error);
            } finally {
                // 只确认本次真实回调的令牌；休眠退出和取消事件无需确认。
                if (!closed && registered && (state == SHUTDOWN_ENTER || state == SUSPEND_ENTER)) {
                    try {
                        call(power, POWER, 5, VehicleApi.object("listener", events.toString(), "token", token), p -> {
                            p.writeStrongBinder(events);
                            p.writeInt(token);
                        }, p -> null);
                    } catch (Exception error) {
                        reportError("车辆电源处理完成确认失败", error);
                    }
                }
            }
        }
    }

    /** Binder 死亡事件只通知一次，避免残留连接的重复恢复任务。 */
    private void handleDeath() {
        synchronized (lock) {
            if (closed || disconnected) return;
            disconnected = true;
        }
        try {
            listener.onDisconnected();
        } catch (RuntimeException error) {
            reportError("车辆电源连接断开派发失败", error);
        }
    }

    /** 关闭监听并移除死亡回调，彻底停止本实例的车辆服务依赖。 */
    @Override public void close() {
        synchronized (lock) { closeLocked(); }
    }

    /** 按登记、死亡监听的逆序清理；关闭后的所有迟到回调直接丢弃。 */
    private void closeLocked() {
        if (closed) return;
        closed = true;
        if (registrationAttempted && power != null && power.isBinderAlive()) {
            try {
                call(power, POWER, 2, VehicleApi.object("listener", events.toString()),
                        p -> p.writeStrongBinder(events), p -> null);
            } catch (Exception ignored) { /* RPC 日志已经记录结果。 */ }
        }
        if (powerLinked) unlink(power);
        if (rootLinked) unlink(root);
        registered = false;
        registrationAttempted = false;
        powerLinked = false;
        rootLinked = false;
        root = null;
        power = null;
    }

    /** 车辆服务可能先一步退出，注销死亡回调失败不影响退出流程。 */
    private void unlink(IBinder binder) {
        if (binder != null) try { binder.unlinkToDeath(death, 0); } catch (RuntimeException ignored) { }
    }

    /** 报告异常时不能让调用方抛出的异常破坏车辆电源处理流程。 */
    private void reportError(String message, Throwable error) {
        Log.w("AutoBrightness", VehicleApi.object("event", "vehicle_power_error", "message", message,
                "error", error == null ? null : error.toString()).toString());
        try {
            listener.onError(error == null ? message : message + "：" + error);
        } catch (RuntimeException ignored) { /* 不向车辆服务抛出应用业务异常。 */ }
    }

    /** 写入已核对的车辆服务请求参数。 */
    private interface Writer { void write(Parcel parcel) throws Exception; }
    /** 在服务端异常头校验后读取真实响应。 */
    private interface Reader<T> { T read(Parcel parcel) throws Exception; }

    /** 发起一次 IPC，统一在 finally 记录完整 JSON 请求、响应及异常，并释放 Parcel。 */
    private static <T> T call(IBinder binder, String descriptor, int transaction, JSONObject request,
            Writer writer, Reader<T> reader) throws Exception {
        Parcel data = Parcel.obtain(), reply = Parcel.obtain();
        T result = null;
        Throwable failure = null;
        try {
            if (binder == null) throw new IllegalStateException("车辆电源接口尚未连接");
            data.writeInterfaceToken(descriptor);
            writer.write(data);
            if (!binder.transact(transaction, data, reply, 0)) throw new RemoteException("不支持车辆电源事务 " + transaction);
            reply.readException();
            result = reader.read(reply);
            return result;
        } catch (Exception error) {
            failure = error;
            throw error;
        } finally {
            try {
                log(descriptor + "#" + transaction, request, result instanceof IBinder ? result.toString() : result, failure);
            } finally {
                reply.recycle();
                data.recycle();
            }
        }
    }

    /** 只记录车辆接口请求、真实响应及异常；不写光照样本，也不保存文件。 */
    private static void log(String operation, JSONObject request, Object response, Throwable error) {
        Log.i("AutoBrightnessRpc", VehicleApi.object("operation", operation, "request", request, "response", response,
                "error", error == null ? null : error.toString()).toString());
    }
}
