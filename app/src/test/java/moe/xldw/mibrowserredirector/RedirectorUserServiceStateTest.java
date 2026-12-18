package moe.xldw.mibrowserredirector;

import org.junit.Test;

import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static moe.xldw.mibrowserredirector.RedirectDispatcher.Submission.ACCEPTED;
import static moe.xldw.mibrowserredirector.RedirectDispatcher.Submission.DUPLICATE;
import static moe.xldw.mibrowserredirector.RedirectDispatcher.Submission.REJECTED;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

public final class RedirectorUserServiceStateTest {
    @Test(timeout = 10_000)
    public void restoreSameConfigurationPreservesQueueDuplicatesAndLastEvent() throws Exception {
        CountDownLatch preparing = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch dequeued = new CountDownLatch(1);
        String first = "https://example.com/first";
        String queued = "https://example.com/queued";
        RedirectorUserService service = new RedirectorUserService((target, url) -> {
            if (first.equals(url)) {
                preparing.countDown();
                release.await();
            } else if (queued.equals(url)) {
                dequeued.countDown();
            }
            throw new IOException("test stops before launching am");
        });
        Transport transport = new Transport();
        try {
            field("systemController").set(service, controllerFor(transport));
            service.enable("browser.a", false);
            RedirectDispatcher dispatcher = dispatcherFor(service);
            RedirectDispatcher.Snapshot original = dispatcher.snapshot();
            assertTrue(original.enabled);
            // The worker may briefly hold the gate while going idle at startup.
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            RedirectDispatcher.Submission submission;
            do {
                submission = dispatcher.trySubmit(original, first);
                if (submission != REJECTED) break;
                Thread.yield();
            } while (System.nanoTime() < deadline);
            assertEquals(ACCEPTED, submission);
            assertTrue(preparing.await(2, TimeUnit.SECONDS));
            assertEquals(ACCEPTED, dispatcher.trySubmit(original, queued));
            String event = service.getLastEvent();
            assertTrue(event.contains("example.com"));

            service.restore(new String("browser.a"), false);
            assertEquals("automatic restore registered the controller again", 1, transport.registrations);
            assertSame(original, dispatcher.snapshot());
            assertEquals(event, service.getLastEvent());
            assertEquals(DUPLICATE, dispatcher.trySubmit(original, first));
            assertEquals(DUPLICATE, dispatcher.trySubmit(original, queued));
            release.countDown();
            assertTrue("queued redirect disappeared", dequeued.await(2, TimeUnit.SECONDS));
        } finally {
            release.countDown();
            closeDispatcher(service);
        }
    }

    @Test
    public void restoreStartsInactiveServiceAndAppliesModeAndTargetChanges() throws Exception {
        RedirectorUserService service = new RedirectorUserService();
        Transport transport = new Transport();
        try {
            field("systemController").set(service, controllerFor(transport));
            RedirectDispatcher dispatcher = dispatcherFor(service);
            service.restore("browser.a", true);
            assertTrue(service.isEnabled());
            assertTrue(dispatcher.snapshot().observeOnly);
            assertEquals(1, transport.registrations);
            service.restore("browser.a", true);
            assertEquals(1, transport.registrations);
            service.restore("browser.a", false);
            assertFalse(dispatcher.snapshot().observeOnly);
            assertEquals(2, transport.registrations);
            service.restore("browser.b", false);
            assertEquals("browser.b", dispatcher.snapshot().target);
            assertEquals(3, transport.registrations);
        } finally {
            closeDispatcher(service);
        }
    }

    @Test
    public void explicitEnableCanReRegisterTheSameConfiguration() throws Exception {
        RedirectorUserService service = new RedirectorUserService();
        Transport transport = new Transport();
        try {
            field("systemController").set(service, controllerFor(transport));
            service.enable("browser.a", true);
            service.enable("browser.a", true);
            assertTrue(service.isEnabled());
            assertEquals(2, transport.registrations);
        } finally {
            closeDispatcher(service);
        }
    }

    @Test(timeout = 20_000)
    public void stateReadsSurviveConcurrentDisable() throws Exception {
        RedirectorUserService service = new RedirectorUserService();
        Field controllerField = field("systemController");
        SystemActivityController controller = controllerFor(new Transport());
        AtomicBoolean done = new AtomicBoolean();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        CountDownLatch started = new CountDownLatch(2);
        Thread[] readers = new Thread[2];
        for (int i = 0; i < readers.length; i++) {
            readers[i] = new Thread(() -> {
                started.countDown();
                try {
                    while (!done.get()) assertNotNull(service.getState());
                } catch (Throwable error) {
                    failure.compareAndSet(null, error);
                }
            }, "service-state-reader-" + i);
            readers[i].setDaemon(true);
            readers[i].start();
        }
        try {
            assertTrue(started.await(2, TimeUnit.SECONDS));
            // Restore only the transport fixture; exercise the real disable path on
            // every iteration, as a stop RPC can overlap an already-started read.
            for (int i = 0; i < 200_000 && failure.get() == null; i++) {
                controllerField.set(service, controller);
                service.disable();
            }
        } finally {
            done.set(true);
            for (Thread reader : readers) reader.join(2000);
            closeDispatcher(service);
        }
        for (Thread reader : readers) assertFalse("state reader did not finish", reader.isAlive());
        if (failure.get() != null) throw new AssertionError("state read raced with disable", failure.get());
    }

    @Test(timeout = 5000)
    public void stateReadDoesNotWaitForDisableHoldingTheServiceMonitor() throws Exception {
        RedirectorUserService service = new RedirectorUserService();
        Transport transport = new Transport();
        transport.block = true;
        field("systemController").set(service, controllerFor(transport));
        CountDownLatch readFinished = new CountDownLatch(1);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread stopper = new Thread(service::disable, "blocked-disable");
        Thread reader = new Thread(() -> {
            try { assertNotNull(service.getState()); }
            catch (Throwable error) { failure.set(error); }
            finally { readFinished.countDown(); }
        }, "independent-state-read");
        stopper.setDaemon(true);
        reader.setDaemon(true);
        try {
            stopper.start();
            assertTrue("disable did not reach the system transport",
                    transport.entered.await(2, TimeUnit.SECONDS));
            reader.start();
            assertTrue("state read must not wait on a blocked disable RPC",
                    readFinished.await(500, TimeUnit.MILLISECONDS));
        } finally {
            transport.release.countDown();
            stopper.join(2000);
            reader.join(2000);
            closeDispatcher(service);
        }
        assertFalse("disable did not finish", stopper.isAlive());
        assertFalse("state reader did not finish", reader.isAlive());
        if (failure.get() != null) throw new AssertionError("state read failed", failure.get());
    }

    private static Field field(String name) throws ReflectiveOperationException {
        Field field = RedirectorUserService.class.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    private static SystemActivityController controllerFor(Transport transport)
            throws ReflectiveOperationException {
        Constructor<SystemActivityController> constructor = SystemActivityController.class
                .getDeclaredConstructor(Object.class, Method.class);
        constructor.setAccessible(true);
        return constructor.newInstance(transport, Transport.class.getMethod("set", Object.class));
    }

    private static RedirectDispatcher dispatcherFor(RedirectorUserService service)
            throws ReflectiveOperationException {
        return (RedirectDispatcher) field("redirectDispatcher").get(service);
    }

    private static void closeDispatcher(RedirectorUserService service) throws Exception {
        RedirectDispatcher dispatcher = dispatcherFor(service);
        dispatcher.close();
        assertTrue(dispatcher.awaitTermination(2, TimeUnit.SECONDS));
    }

    public static final class Transport {
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        boolean block;
        int registrations;

        public void set(Object controller) throws InterruptedException {
            if (controller != null) registrations++;
            if (block) {
                entered.countDown();
                release.await();
            }
        }
    }
}
