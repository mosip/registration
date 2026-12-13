package io.mosip.registration.processor.core.abstractverticle;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.concurrent.atomic.AtomicReference;

import org.apache.activemq.command.ActiveMQBytesMessage;
import org.apache.activemq.util.ByteSequence;
import org.junit.Before;
import org.junit.Test;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.util.ReflectionTestUtils;

import io.mosip.registration.processor.core.constant.HealthConstant;
import io.mosip.registration.processor.core.queue.factory.MosipQueue;
import io.mosip.registration.processor.core.queue.factory.QueueListener;
import io.mosip.registration.processor.core.spi.queue.MosipQueueConnectionFactory;
import io.mosip.registration.processor.core.spi.queue.MosipQueueManager;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.ext.healthchecks.Status;

public class StageHealthCheckHandlerQueueTest {

	private StageHealthCheckHandler handler;
	private MosipQueueManager<MosipQueue, byte[]> queueManager;
	private MosipQueueConnectionFactory<MosipQueue> connectionFactory;
	private final AtomicReference<QueueListener> listener = new AtomicReference<>();

	@Before
	@SuppressWarnings("unchecked")
	public void setUp() {
		MockEnvironment environment = new MockEnvironment()
				.withProperty(HealthConstant.QUEUE_TRUSTED_PACKAGE, "io.mosip.*");
		handler = new StageHealthCheckHandler(mock(Vertx.class), null, null, null, environment);

		queueManager = mock(MosipQueueManager.class);
		connectionFactory = mock(MosipQueueConnectionFactory.class);
		when(connectionFactory.createConnection(anyString(), any(), any(), any(), anyList()))
				.thenReturn(mock(MosipQueue.class));
		doAnswer(invocation -> {
			listener.set(invocation.getArgument(2));
			return null;
		}).when(queueManager).consume(any(), anyString(), any(QueueListener.class));
	}

	@Test
	public void everyCheckIsAnsweredNotOnlyTheFirst() {
		for (int i = 0; i < 3; i++) {
			Promise<Status> promise = Promise.promise();
			handler.queueHealthChecker(promise, queueManager, connectionFactory);
			listener.get().setListener(reply("Ping"));

			assertTrue("check " + (i + 1) + " was never completed", promise.future().isComplete());
			assertTrue(promise.future().result().isOk());
		}
		verify(queueManager, times(1)).consume(any(), eq(HealthConstant.QUEUE_ADDRESS), any(QueueListener.class));
	}

	@Test
	public void wrongReplyIsReportedAsDown() {
		Promise<Status> promise = Promise.promise();
		handler.queueHealthChecker(promise, queueManager, connectionFactory);
		listener.get().setListener(reply("something else"));

		assertTrue(promise.future().isComplete());
		assertFalse(promise.future().result().isOk());
	}

	@Test
	public void replyWithoutPendingCheckIsIgnored() {
		Promise<Status> promise = Promise.promise();
		handler.queueHealthChecker(promise, queueManager, connectionFactory);
		listener.get().setListener(reply("Ping"));
		listener.get().setListener(reply("Ping"));

		assertTrue(promise.future().result().isOk());
	}

	@Test
	public void overlappingChecksAreAllAnswered() {
		Promise<Status> first = Promise.promise();
		Promise<Status> second = Promise.promise();
		handler.queueHealthChecker(first, queueManager, connectionFactory);
		handler.queueHealthChecker(second, queueManager, connectionFactory);
		listener.get().setListener(reply("Ping"));

		assertTrue("first check was never completed", first.future().isComplete());
		assertTrue(first.future().result().isOk());
		assertTrue("second check was never completed", second.future().isComplete());
		assertTrue(second.future().result().isOk());
	}

	@Test
	public void failedFirstSendRegistersNoListener() {
		doThrow(new RuntimeException("broker unavailable")).when(queueManager)
				.send(any(), any(byte[].class), anyString());
		Promise<Status> promise = Promise.promise();
		handler.queueHealthChecker(promise, queueManager, connectionFactory);

		assertFalse(promise.future().result().isOk());
		verify(queueManager, never()).consume(any(), anyString(), any(QueueListener.class));
	}

	@Test
	public void timedOutCheckLeavesTheWaitingList() {
		Promise<Status> promise = Promise.promise();
		handler.queueHealthChecker(promise, queueManager, connectionFactory);
		promise.tryFail("timed out");

		Collection<?> waiting = (Collection<?>) ReflectionTestUtils.getField(handler, "waitingQueueChecks");
		assertTrue(waiting.isEmpty());
	}

	private static ActiveMQBytesMessage reply(String text) {
		ActiveMQBytesMessage message = new ActiveMQBytesMessage();
		message.setContent(new ByteSequence(text.getBytes(StandardCharsets.UTF_8)));
		return message;
	}
}
