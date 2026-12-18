package moe.xldw.mibrowserredirector;

import android.content.SharedPreferences;
import android.widget.TextView;
import moe.xldw.mibrowserredirector.privilege.PrivilegeRuntime;
import moe.xldw.mibrowserredirector.privilege.PrivilegeRuntimeTest.FakeBackend;
import java.lang.reflect.*;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import org.junit.Test;
import static org.junit.Assert.*;

/** Actual Activity callback methods with AGP's mock Android runtime; not a rendered UI test. */
public class MainActivityLifecycleTest {
    private static class Session implements PrivilegeRuntime.ServiceSession {
        private volatile boolean allowed = true;
        public boolean allowsServiceCommands(android.os.IBinder candidate) { return allowed; }
        public void rejectServiceCommands(android.os.IBinder rejected) { allowed = false; }
        public PrivilegeRuntime.BackendId backendId() { return PrivilegeRuntime.BackendId.STELLAR; }
        public void remove() { }
        public void detach() { }
        public boolean isCurrent() { return true; }
    }
    private static MainActivity activity() throws Exception {
        return activity(new HashMap<>(Map.of("desired_enabled", true)));
    }
    private static MainActivity activity(Map<String, Object> store) throws Exception {
        return activity(store, () -> true);
    }
    private static MainActivity activity(Map<String, Object> store, BooleanSupplier commit) throws Exception {
        MainActivity activity = new MainActivity();
        set(activity, "statusText", new TextView(null));
        set(activity, "eventText", new TextView(null));
        SharedPreferences.Editor editor = (SharedPreferences.Editor) Proxy.newProxyInstance(
                SharedPreferences.Editor.class.getClassLoader(), new Class<?>[]{SharedPreferences.Editor.class},
                (proxy, method, args) -> {
                    if (method.getName().startsWith("put")) store.put((String) args[0], args[1]);
                    if (method.getName().equals("remove")) store.remove(args[0]);
                    if (method.getName().equals("commit")) return commit.getAsBoolean();
                    return proxy;
                });
        SharedPreferences preferences = (SharedPreferences) Proxy.newProxyInstance(
                SharedPreferences.class.getClassLoader(), new Class<?>[]{SharedPreferences.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "edit" -> editor;
                    case "getString", "getBoolean" -> store.getOrDefault(args[0], args[1]);
                    case "contains" -> store.containsKey(args[0]);
                    default -> throw new AssertionError(method);
                });
        set(activity, "preferences", preferences);
        return activity;
    }
    private static void set(Object target, String name, Object value) throws Exception {
        Field field = MainActivity.class.getDeclaredField(name); field.setAccessible(true); field.set(target, value);
    }
    private static Object get(Object target, String name) throws Exception {
        Field field = MainActivity.class.getDeclaredField(name); field.setAccessible(true); return field.get(target);
    }
    private static void invoke(Object target, String name) throws Exception {
        Method method = MainActivity.class.getDeclaredMethod(name); method.setAccessible(true); method.invoke(target);
    }

    @Test public void permissionDenialKeepsOnlyAnExistingOwner() throws Exception {
        Method result = MainActivity.class.getDeclaredMethod("handlePermissionResult",
                PrivilegeRuntime.BackendId.class, int.class, boolean.class);
        result.setAccessible(true);
        for (boolean existing : new boolean[]{false, true}) {
            Map<String, Object> store = new HashMap<>();
            store.put("desired_enabled", true);
            if (existing) store.put("active_privilege_backend", "stellar");
            MainActivity activity = activity(store);
            invoke(activity, "claimOperation");
            set(activity, "pendingEnablePackage", "org.example.browser");
            set(activity, "operationBackend", PrivilegeRuntime.BackendId.STELLAR);
            set(activity, "pendingPermissionRequestCode", 6101);
            result.invoke(activity, PrivilegeRuntime.BackendId.STELLAR, 6101, false);
            assertEquals(existing ? "stellar" : null, store.get("active_privilege_backend"));
            assertEquals(false, store.get("desired_enabled"));
            assertEquals(-1, get(activity, "pendingPermissionRequestCode"));
        }
    }

    @Test public void idleStopAndCancelBeforeBindingNeverRequestPermissionOrBind() throws Exception {
        for (boolean requesting : new boolean[]{false, true}) {
            Map<String, Object> store = new HashMap<>();
            MainActivity activity = activity(store, () -> { throw new AssertionError("idle stop blocked on disk"); });
            if (requesting) {
                invoke(activity, "claimOperation");
                store.put("desired_enabled", true);
                set(activity, "pendingEnablePackage", "org.example.browser");
                set(activity, "pendingPermissionRequestCode", 6101);
                set(activity, "operationBackend", PrivilegeRuntime.BackendId.STELLAR);
            }
            invoke(activity, "requestDisable");
            assertEquals(false, store.get("desired_enabled"));
            assertFalse((Boolean) get(activity, "managerPending"));
            assertFalse((Boolean) get(activity, "pendingStop"));
            assertEquals(-1, get(activity, "pendingPermissionRequestCode"));
            assertNull(store.get("active_privilege_backend"));
            assertEquals("STOPPED", get(activity, "lifecycleState").toString());
        }
    }

    @Test public void stellarWaitsForPreferencesOffUiThreadBeforeStarting() throws Exception {
        for (boolean saved : new boolean[]{false, true}) {
            Map<String, Object> store = new HashMap<>();
            AtomicReference<Thread> writer = new AtomicReference<>();
            MainActivity activity = activity(store, () -> {
                writer.set(Thread.currentThread());
                return saved;
            });
            invoke(activity, "getOrCreateVerificationToken");
            Object token = store.get("stellar_verification_token");
            assertNotNull(token);
            invoke(activity, "getOrCreateVerificationToken");
            assertEquals(token, store.get("stellar_verification_token"));
            assertNull("page creation must not block on disk", writer.get());
            FakeBackend backend = new FakeBackend(PrivilegeRuntime.BackendId.STELLAR, true, true);
            set(activity, "privilegeRuntime", backend.runtime());
            invoke(activity, "claimOperation");
            set(activity, "operationBackend", backend.id());
            set(activity, "pendingEnablePackage", "org.example.browser");
            invoke(activity, "bindForPendingAction");
            CountDownLatch drained = new CountDownLatch(1);
            ((ServiceTaskRunner) get(activity, "SERVICE_TASKS")).executeIo(drained::countDown);
            assertTrue(drained.await(2, TimeUnit.SECONDS));
            assertNotNull(writer.get());
            assertNotSame(Thread.currentThread(), writer.get());
            assertEquals(saved ? 1 : 0, backend.bindCount());
        }
    }

    @Test public void supersededStellarBindDoesNotStartAfterSlowPreferenceWrite() throws Exception {
        CountDownLatch saving = new CountDownLatch(1);
        CountDownLatch resume = new CountDownLatch(1);
        MainActivity activity = activity(new HashMap<>(), () -> {
            saving.countDown();
            try {
                return resume.await(2, TimeUnit.SECONDS);
            } catch (InterruptedException error) {
                throw new AssertionError(error);
            }
        });
        FakeBackend backend = new FakeBackend(PrivilegeRuntime.BackendId.STELLAR, true, true);
        set(activity, "privilegeRuntime", backend.runtime());
        invoke(activity, "claimOperation");
        set(activity, "operationBackend", backend.id());
        set(activity, "pendingEnablePackage", "org.example.browser");
        invoke(activity, "bindForPendingAction");
        try {
            assertTrue(saving.await(2, TimeUnit.SECONDS));
            invoke(activity, "claimOperation");
        } finally {
            resume.countDown();
        }
        CountDownLatch drained = new CountDownLatch(1);
        ((ServiceTaskRunner) get(activity, "SERVICE_TASKS")).executeIo(drained::countDown);
        assertTrue(drained.await(2, TimeUnit.SECONDS));
        assertEquals(0, backend.bindCount());
    }

    @SuppressWarnings("unchecked")
    @Test public void restoreRejectsMissingAppliedTargetAndDoesNotAdoptDraft() throws Exception {
        Map<String, Object> store = new HashMap<>();
        store.put("browser_package", "org.example.browser");
        store.put("selected_browser_package", "org.example.draft");
        MainActivity activity = activity(store);
        List<BrowserOption> browsers = (List<BrowserOption>) get(activity, "browsers");
        invoke(activity, "restorePendingEnable");
        assertNull(get(activity, "pendingEnablePackage"));
        browsers.add(new BrowserOption("Draft", "org.example.draft"));
        invoke(activity, "restorePendingEnable");
        assertNull(get(activity, "pendingEnablePackage"));
        browsers.add(new BrowserOption("Applied", "org.example.browser"));
        invoke(activity, "restorePendingEnable");
        assertEquals("org.example.browser", get(activity, "pendingEnablePackage"));
    }

    @SuppressWarnings("unchecked")
    @Test public void onlyAutomaticRecoveryUsesTheNonDestructiveServiceCall() throws Exception {
        for (boolean restore : new boolean[]{true, false}) {
            Map<String, Object> store = new HashMap<>();
            store.put("browser_package", "org.example.browser");
            MainActivity activity = activity(store);
            invoke(activity, "claimOperation");
            ((List<BrowserOption>) get(activity, "browsers")).add(
                    new BrowserOption("Applied", "org.example.browser"));
            if (restore) invoke(activity, "restorePendingEnable");
            else set(activity, "pendingEnablePackage", "org.example.browser");
            CountDownLatch called = new CountDownLatch(1);
            AtomicReference<String> command = new AtomicReference<>();
            IRedirectorService remote = (IRedirectorService) Proxy.newProxyInstance(
                    IRedirectorService.class.getClassLoader(), new Class<?>[]{IRedirectorService.class},
                    (proxy, method, args) -> {
                        if (method.getName().equals("isEnabled")) return true;
                        command.set(method.getName());
                        called.countDown();
                        return "ok";
                    });
            set(activity, "serviceSession", new Session());
            set(activity, "browserHandlesWebLinks", (java.util.function.Predicate<String>)
                    target -> "org.example.browser".equals(target));
            set(activity, "remoteBinder", binder(true));
            set(activity, "remoteService", remote);
            invoke(activity, "executeEnable");
            assertTrue(called.await(2, TimeUnit.SECONDS));
            assertEquals(restore ? "restore" : "enable", command.get());
        }
    }

    @SuppressWarnings("unchecked")
    @Test public void rechecksSavedBrowserAfterBindingEvenWhenPickerStillListsIt() throws Exception {
        MainActivity activity = activity(new HashMap<>(Map.of("browser_package", "org.example.browser")));
        invoke(activity, "claimOperation");
        ((List<BrowserOption>) get(activity, "browsers")).add(new BrowserOption("Applied", "org.example.browser"));
        invoke(activity, "restorePendingEnable");
        AtomicReference<String> attempt = new AtomicReference<>();
        set(activity, "browserHandlesWebLinks", (java.util.function.Predicate<String>) target -> {
            attempt.set(target);
            return false;
        });
        set(activity, "serviceSession", new Session());
        set(activity, "remoteBinder", binder(true));
        set(activity, "remoteService", Proxy.newProxyInstance(IRedirectorService.class.getClassLoader(),
                new Class<?>[]{IRedirectorService.class}, (proxy, method, args) -> {
                    attempt.set("unexpected service call: " + method.getName());
                    return method.getReturnType() == boolean.class ? true : "error";
                }));
        invoke(activity, "executeEnable");
        CountDownLatch drained = new CountDownLatch(1);
        ((ServiceTaskRunner) get(activity, "SERVICE_TASKS")).executeIo(drained::countDown);
        assertTrue(drained.await(2, TimeUnit.SECONDS));
        assertEquals("org.example.browser", attempt.get());
    }

    private static android.os.IBinder binder(boolean alive) {
        return (android.os.IBinder) Proxy.newProxyInstance(android.os.IBinder.class.getClassLoader(),
                new Class<?>[]{android.os.IBinder.class}, (proxy, method, args) -> {
                    if (method.getName().equals("isBinderAlive")) return alive;
                    throw new AssertionError("Unexpected Binder call " + method);
                });
    }

    private static PrivilegeRuntime.BackendSnapshot snapshot(boolean authorized) throws Exception {
        Constructor<PrivilegeRuntime.BackendSnapshot> constructor =
                PrivilegeRuntime.BackendSnapshot.class.getDeclaredConstructor(
                        PrivilegeRuntime.BackendId.class, boolean.class, boolean.class,
                        boolean.class, int.class, int.class);
        constructor.setAccessible(true);
        return constructor.newInstance(PrivilegeRuntime.BackendId.STELLAR, true, authorized, false, 2000, 103);
    }

    @SuppressWarnings("unchecked")
    @Test public void refreshDropsDeadEndpointButKeepsOwnerForReconnection() throws Exception {
        Map<String, Object> store = new HashMap<>();
        store.put("browser_package", "org.example.browser");
        store.put("desired_enabled", true);
        store.put("active_privilege_backend", "stellar");
        MainActivity activity = activity(store);
        ((List<BrowserOption>) get(activity, "browsers")).add(
                new BrowserOption("Applied", "org.example.browser"));
        set(activity, "serviceSession", new Session());
        set(activity, "remoteBinder", binder(false));
        set(activity, "remoteService", Proxy.newProxyInstance(IRedirectorService.class.getClassLoader(),
                new Class<?>[]{IRedirectorService.class}, (proxy, method, args) -> null));
        Method refresh = MainActivity.class.getDeclaredMethod("refreshWithBackend",
                PrivilegeRuntime.BackendId.class, PrivilegeRuntime.BackendSnapshot.class);
        refresh.setAccessible(true);
        refresh.invoke(activity, PrivilegeRuntime.BackendId.STELLAR, snapshot(true));
        assertNull(get(activity, "remoteService"));
        assertNull(get(activity, "remoteBinder"));
        assertNull(get(activity, "serviceSession"));
        assertEquals("stellar", store.get("active_privilege_backend"));
        assertEquals(true, store.get("desired_enabled"));
    }

    @Test public void authorizationDetectedOnRefreshInvalidatesLateDenial() throws Exception {
        Map<String, Object> store = new HashMap<>();
        store.put("desired_enabled", true);
        MainActivity activity = activity(store);
        invoke(activity, "claimOperation");
        set(activity, "pendingEnablePackage", "org.example.browser");
        set(activity, "pendingPermissionRequestCode", 6101);
        set(activity, "operationBackend", PrivilegeRuntime.BackendId.STELLAR);
        Method check = MainActivity.class.getDeclaredMethod("ensurePrivilegePermission",
                PrivilegeRuntime.BackendSnapshot.class);
        check.setAccessible(true);
        assertEquals(true, check.invoke(activity, snapshot(true)));
        Method result = MainActivity.class.getDeclaredMethod("handlePermissionResult",
                PrivilegeRuntime.BackendId.class, int.class, boolean.class);
        result.setAccessible(true);
        result.invoke(activity, PrivilegeRuntime.BackendId.STELLAR, 6101, false);
        assertEquals(-1, get(activity, "pendingPermissionRequestCode"));
        assertEquals(true, store.get("desired_enabled"));
    }

    @Test public void startupFailureOnlyReleasesFirstBinding() throws Exception {
        for (boolean existing : new boolean[]{true, false}) {
            Map<String, Object> store = new HashMap<>();
            store.put("active_privilege_backend", "stellar");
            store.put("desired_enabled", true);
            MainActivity activity = activity(store);
            Session session = new Session();
            set(activity, "serviceSession", session);
            set(activity, "bindingHadOwner", existing);
            PrivilegeRuntime.ServiceCallback callback =
                    (PrivilegeRuntime.ServiceCallback) get(activity, "userServiceCallback");
            callback.onServiceStartFailed(session, 4, "start failed");
            assertEquals(existing ? "stellar" : null, store.get("active_privilege_backend"));
            assertEquals(false, store.get("desired_enabled"));
            assertNull(get(activity, "serviceSession"));
        }
    }

    @Test public void timedOutFirstStellarBindingAcceptsOnlyItsOwnDefinitiveFailure() throws Exception {
        Map<String, Object> store = new HashMap<>();
        store.put("active_privilege_backend", "stellar");
        store.put("desired_enabled", false);
        MainActivity activity = activity(store);
        invoke(activity, "claimOperation");
        Session session = new Session();
        set(activity, "serviceSession", session);
        set(activity, "latestBindingToken", 2);
        set(activity, "connectionToken", 3);
        Method method = MainActivity.class.getDeclaredMethod("acceptStartFailure", int.class, int.class,
                PrivilegeRuntime.ServiceSession.class, int.class, String.class);
        method.setAccessible(true);
        int epoch = (int) get(activity, "operationEpoch");
        method.invoke(activity, epoch, 1, session, 4, "stale failure");
        assertSame(session, get(activity, "serviceSession"));
        method.invoke(activity, epoch, 2, session, 4, "no service");
        assertNull(get(activity, "serviceSession"));
        assertNull(store.get("active_privilege_backend"));
    }
    @Test public void disconnectDuringReadMustAllowReadOnReplacementSession() throws Exception {
        MainActivity activity = activity(); Session old = new Session();
        set(activity, "serviceSession", old); set(activity, "stateReadPending", true);
        PrivilegeRuntime.ServiceCallback callback = (PrivilegeRuntime.ServiceCallback) get(activity, "userServiceCallback");
        callback.onServiceDisconnected(old);
        assertFalse("disconnect left the old read permanently pending", (Boolean) get(activity, "stateReadPending"));
        Session replacement = new Session(); set(activity, "serviceSession", replacement);
        IRedirectorService remote = (IRedirectorService) Proxy.newProxyInstance(
                IRedirectorService.class.getClassLoader(), new Class<?>[]{IRedirectorService.class},
                (proxy, method, args) -> null);
        set(activity, "remoteService", remote);
        invoke(activity, "refreshRemoteState");
        assertTrue("replacement read was not admitted", (Boolean) get(activity, "stateReadPending"));
        invoke(activity, "clearPendingActions");
    }
    @Test public void clearingPendingActionsMustAlsoCancelReadOwnership() throws Exception {
        MainActivity activity = activity(); set(activity, "stateReadPending", true);
        invoke(activity, "clearPendingActions");
        assertFalse("cancel invalidated token but left pending flag", (Boolean) get(activity, "stateReadPending"));
    }

    @Test public void rejectedIdentityNeverInvokesBusinessDisableOrDestroy() throws Exception {
        java.util.concurrent.atomic.AtomicBoolean alive = new java.util.concurrent.atomic.AtomicBoolean(true);
        android.os.IBinder binder = (android.os.IBinder) Proxy.newProxyInstance(
                android.os.IBinder.class.getClassLoader(), new Class<?>[]{android.os.IBinder.class},
                (proxy, method, args) -> {
                    if (method.getName().equals("isBinderAlive") || method.getName().equals("pingBinder")) return alive.get();
                    throw new AssertionError("rejected Binder transaction: " + method.getName());
                });
        IRedirectorService rejected = (IRedirectorService) Proxy.newProxyInstance(
                IRedirectorService.class.getClassLoader(), new Class<?>[]{IRedirectorService.class},
                (proxy, method, args) -> { throw new AssertionError("rejected business call: " + method.getName()); });
        Session session = new Session() {
            @Override public boolean allowsServiceCommands(android.os.IBinder candidate) { return false; }
            @Override public android.os.IBinder cleanupBinder() { return binder; }
            @Override public void remove() { alive.set(false); }
        };
        Method method = MainActivity.class.getDeclaredMethod("performStop", IRedirectorService.class,
                android.os.IBinder.class, PrivilegeRuntime.ServiceSession.class, long.class);
        method.setAccessible(true);
        UserServiceStopper.Result result = (UserServiceStopper.Result) method.invoke(activity(), rejected, binder, session, 400L);
        assertTrue(result.detail, result.stopped);
    }

    @Test public void callbacksDuringStopMustNotDiscardIdentityOrRepopulateEndpoint() throws Exception {
        MainActivity activity = activity(); Session session = new Session();
        set(activity, "serviceSession", session); set(activity, "stopWorkerRunning", true);
        PrivilegeRuntime.ServiceCallback callback = (PrivilegeRuntime.ServiceCallback) get(activity, "userServiceCallback");
        android.os.IBinder binder = (android.os.IBinder) Proxy.newProxyInstance(
                android.os.IBinder.class.getClassLoader(), new Class<?>[]{android.os.IBinder.class},
                (proxy, method, args) -> null);
        callback.onServiceConnected(session, binder);
        assertNull("late connect repopulated an endpoint being stopped", get(activity, "remoteService"));
        callback.onServiceDisconnected(session);
        assertSame("disconnect discarded cleanup owner before confirmation", session, get(activity, "serviceSession"));
    }

    @Test public void stopBeforeProtocolVerificationUsesOnlySourceManager() throws Exception {
        assertStopProtocolGate(false, true);
    }

    @Test public void verifiedConnectionStillDisablesBeforeSourceManagerRemoval() throws Exception {
        assertStopProtocolGate(true, true);
    }

    @Test public void preferenceFailureDoesNotPreventVerifiedServiceCleanup() throws Exception {
        assertStopProtocolGate(true, false);
    }

    @Test public void unverifiedBinderMustNotBeDestroyedWhenManagerCannotRemoveIt() throws Exception {
        MainActivity activity = activity();
        java.util.concurrent.atomic.AtomicInteger businessCalls = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicInteger removals = new java.util.concurrent.atomic.AtomicInteger();
        IRedirectorService candidate = (IRedirectorService) Proxy.newProxyInstance(
                IRedirectorService.class.getClassLoader(), new Class<?>[]{IRedirectorService.class},
                (proxy, method, args) -> { businessCalls.incrementAndGet(); return "未验证的服务"; });
        android.os.IBinder binder = (android.os.IBinder) Proxy.newProxyInstance(
                android.os.IBinder.class.getClassLoader(), new Class<?>[]{android.os.IBinder.class},
                (proxy, method, args) -> {
                    if (method.getName().equals("queryLocalInterface")) return candidate;
                    if (method.getName().equals("isBinderAlive") || method.getName().equals("pingBinder")) return true;
                    businessCalls.incrementAndGet();
                    return method.getReturnType() == boolean.class ? true : null;
                });
        Session session = new Session() {
            @Override public android.os.IBinder cleanupBinder() { return binder; }
            @Override public void remove() { removals.incrementAndGet(); }
        };
        Method stop = MainActivity.class.getDeclaredMethod("performStop", IRedirectorService.class,
                android.os.IBinder.class, PrivilegeRuntime.ServiceSession.class, long.class);
        stop.setAccessible(true);
        UserServiceStopper.Result result = (UserServiceStopper.Result) stop.invoke(activity, null, binder, session, 200L);
        assertFalse("a live unverified Binder cannot count as stopped", result.stopped);
        assertEquals("manager-only cleanup must still be attempted", 1, removals.get());
        assertEquals("neither disable nor destroy may reach an unverified cleanup Binder", 0, businessCalls.get());
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(1);
        while (UserServiceStopper.hasPendingCalls() && System.nanoTime() < deadline) Thread.yield();
        assertFalse("bounded stop worker did not finish", UserServiceStopper.hasPendingCalls());
    }

    private static void assertStopProtocolGate(boolean verified, boolean saved) throws Exception {
        AtomicReference<Thread> writer = new AtomicReference<>();
        MainActivity activity = activity(new HashMap<>(Map.of("desired_enabled", false)), () -> {
            writer.set(Thread.currentThread());
            return saved;
        });
        java.util.concurrent.atomic.AtomicBoolean alive = new java.util.concurrent.atomic.AtomicBoolean(true);
        java.util.concurrent.atomic.AtomicInteger protocolReads = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicInteger disableCalls = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicInteger removals = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.CountDownLatch confirmed = new java.util.concurrent.CountDownLatch(1);
        IRedirectorService candidate = (IRedirectorService) Proxy.newProxyInstance(
                IRedirectorService.class.getClassLoader(), new Class<?>[]{IRedirectorService.class},
                (proxy, method, args) -> {
                    if (method.getName().equals("disable")) {
                        assertNotNull("stop preference must precede disable", writer.get());
                        disableCalls.incrementAndGet();
                        return "已停用";
                    }
                    if (method.getName().equals("getProtocolVersion")
                            || method.getName().equals("getServiceGeneration")) {
                        protocolReads.incrementAndGet();
                        return -999;
                    }
                    throw new AssertionError("unexpected business call: " + method.getName());
                });
        android.os.IBinder binder = (android.os.IBinder) Proxy.newProxyInstance(
                android.os.IBinder.class.getClassLoader(), new Class<?>[]{android.os.IBinder.class},
                (proxy, method, args) -> {
                    if (method.getName().equals("queryLocalInterface")) return candidate;
                    if (method.getName().equals("isBinderAlive") || method.getName().equals("pingBinder")) return alive.get();
                    throw new AssertionError("unexpected Binder transaction: " + method.getName());
                });
        Session session = new Session() {
            @Override public android.os.IBinder cleanupBinder() { return binder; }
            @Override public void remove() { removals.incrementAndGet(); alive.set(false); }
            @Override public void onStopConfirmed() { confirmed.countDown(); }
        };
        set(activity, "serviceSession", session);
        set(activity, "pendingStop", true);
        invoke(activity, "claimOperation");
        int epoch = (Integer) get(activity, "operationEpoch");
        try {
            if (verified) {
                Method verify = MainActivity.class.getDeclaredMethod("finishServiceVerification", int.class,
                        PrivilegeRuntime.ServiceSession.class, IRedirectorService.class, android.os.IBinder.class,
                        int.class, int.class, String.class);
                verify.setAccessible(true);
                verify.invoke(activity, epoch, session, candidate, binder,
                        ServiceIdentity.PROTOCOL_VERSION, ServiceIdentity.USER_SERVICE_GENERATION, null);
            } else {
                PrivilegeRuntime.ServiceCallback callback = (PrivilegeRuntime.ServiceCallback) get(activity, "userServiceCallback");
                callback.onServiceConnected(session, binder);
            }
            assertTrue("source-manager cleanup did not complete", confirmed.await(2, java.util.concurrent.TimeUnit.SECONDS));
            assertNotNull(writer.get());
            assertNotSame(Thread.currentThread(), writer.get());
            assertEquals("stopping must not wait for protocol RPCs", 0, protocolReads.get());
            assertEquals("disable must require successful protocol verification", verified ? 1 : 0, disableCalls.get());
            assertEquals("source manager must remove its own service", 1, removals.get());
            assertFalse("stop confirmation requires Binder death", alive.get());
        } finally {
            Method end = MainActivity.class.getDeclaredMethod("endGlobalStop", int.class);
            end.setAccessible(true); end.invoke(activity, epoch);
        }
    }

    @Test public void failedProtocolVerificationRevokesBusinessCallsBeforeCleanup() throws Exception {
        assertProtocolCleanup(false);
    }

    @Test public void timedOutProtocolVerificationRevokesBusinessCallsBeforeCleanup() throws Exception {
        assertProtocolCleanup(true);
    }

    private static void assertProtocolCleanup(boolean timeout) throws Exception {
        MainActivity activity = activity();
        java.util.concurrent.atomic.AtomicBoolean alive = new java.util.concurrent.atomic.AtomicBoolean(true);
        java.util.concurrent.atomic.AtomicInteger businessCalls = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.CountDownLatch confirmed = new java.util.concurrent.CountDownLatch(1);
        android.os.IBinder binder = (android.os.IBinder) Proxy.newProxyInstance(
                android.os.IBinder.class.getClassLoader(), new Class<?>[]{android.os.IBinder.class},
                (proxy, method, args) -> {
                    if (method.getName().equals("isBinderAlive") || method.getName().equals("pingBinder")) return alive.get();
                    businessCalls.incrementAndGet();
                    return method.getReturnType() == boolean.class ? false : null;
                });
        IRedirectorService candidate = (IRedirectorService) Proxy.newProxyInstance(
                IRedirectorService.class.getClassLoader(), new Class<?>[]{IRedirectorService.class},
                (proxy, method, args) -> { businessCalls.incrementAndGet(); return "must not call rejected endpoint"; });
        Session session = new Session() {
            @Override public android.os.IBinder cleanupBinder() { return binder; }
            @Override public void remove() { alive.set(false); }
            @Override public void onStopConfirmed() { confirmed.countDown(); }
        };
        set(activity, "serviceSession", session);
        set(activity, "remoteService", candidate);
        set(activity, "remoteBinder", binder);
        invoke(activity, "claimOperation");
        int epoch = (Integer) get(activity, "operationEpoch");
        Method verify = MainActivity.class.getDeclaredMethod("finishServiceVerification", int.class,
                PrivilegeRuntime.ServiceSession.class, IRedirectorService.class, android.os.IBinder.class,
                int.class, int.class, String.class);
        verify.setAccessible(true);
        try {
            if (timeout) {
                Method expire = MainActivity.class.getDeclaredMethod("finishRpcTimeout", int.class, int.class,
                        IRedirectorService.class, android.os.IBinder.class, PrivilegeRuntime.ServiceSession.class,
                        boolean.class, String.class);
                expire.setAccessible(true);
                expire.invoke(activity, epoch, (Integer) get(activity, "rpcToken"), candidate, binder,
                        session, true, "injected protocol timeout");
            } else {
                verify.invoke(activity, epoch, session, candidate, binder, -1, -1, "injected protocol read failure");
            }
            assertTrue("source-manager cleanup did not complete", confirmed.await(2, java.util.concurrent.TimeUnit.SECONDS));
            assertFalse("protocol failure did not revoke business permission", session.allowsServiceCommands(binder));
            assertEquals("business RPC reached a protocol-rejected service", 0, businessCalls.get());
        } finally {
            Method end = MainActivity.class.getDeclaredMethod("endGlobalStop", int.class);
            end.setAccessible(true); end.invoke(activity, epoch);
        }
    }
}
