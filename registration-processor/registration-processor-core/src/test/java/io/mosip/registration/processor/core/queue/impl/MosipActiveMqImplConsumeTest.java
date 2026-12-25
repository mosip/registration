package io.mosip.registration.processor.core.queue.impl;

import static org.junit.Assert.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.apache.activemq.ActiveMQConnection;
import org.apache.activemq.ActiveMQConnectionFactory;
import org.apache.activemq.command.ActiveMQQueue;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import io.mosip.registration.processor.core.queue.factory.MosipActiveMq;
import io.mosip.registration.processor.core.queue.factory.QueueListener;
import jakarta.jms.BytesMessage;
import jakarta.jms.Message;
import jakarta.jms.MessageConsumer;
import jakarta.jms.MessageProducer;
import jakarta.jms.Queue;
import jakarta.jms.Session;

public class MosipActiveMqImplConsumeTest {

	private static final String ABIS_QUEUE = "abis-to-mosip";
	private static final String ADJUDICATION_QUEUE = "adjudication-to-mosip";
	private static final int STARTS = 3000;
	private static final long OVERLAP_NANOS = TimeUnit.MICROSECONDS.toNanos(200);

	private final ExecutorService threads = Executors.newFixedThreadPool(2);
	private final List<String> consumedQueues = new CopyOnWriteArrayList<>();
	private final AtomicInteger creatingQueue = new AtomicInteger();

	private ActiveMQConnectionFactory factory;
	private ActiveMQConnection connection;
	private MosipActiveMq mosipQueue;
	private MessageConsumer consumer;

	@Before
	public void setUp() throws Exception {
		consumer = mock(MessageConsumer.class);
		connection = mock(ActiveMQConnection.class);
		when(connection.isStarted()).thenReturn(true);
		when(connection.createSession(anyBoolean(), anyInt())).thenReturn(session());
		factory = mock(ActiveMQConnectionFactory.class);
		when(factory.createConnection()).thenReturn(connection);
		mosipQueue = mock(MosipActiveMq.class);
		when(mosipQueue.getActiveMQConnectionFactory()).thenReturn(factory);
		when(mosipQueue.getQueueName()).thenReturn("ACTIVEMQ");
	}

	@After
	public void tearDown() {
		threads.shutdownNow();
	}

	@Test
	public void should_consumeOwnQueues_when_stagesStartTogether() throws Exception {
		MosipActiveMqImpl queueManager = new MosipActiveMqImpl();
		List<String> expected = Arrays.asList(ABIS_QUEUE, ADJUDICATION_QUEUE);

		for (int start = 0; start < STARTS; start++) {
			consumedQueues.clear();
			consumeTogether(queueManager);

			List<String> actual = new ArrayList<>(consumedQueues);
			actual.sort(null);
			assertEquals("start " + start, expected, actual);
		}
	}

	@Test
	public void should_shareOneConnection_when_stagesStartTogether() throws Exception {
		when(factory.createConnection()).thenAnswer(invocation -> {
			Thread.sleep(100);
			return connection;
		});

		consumeTogether(new MosipActiveMqImpl());

		verify(factory, times(1)).createConnection();
	}

	@Test
	public void should_allowListenerToSend_when_anotherStageRegisters() throws Exception {
		MosipActiveMqImpl queueManager = new MosipActiveMqImpl();
		List<Boolean> sent = new CopyOnWriteArrayList<>();
		doAnswer(invocation -> {
			Future<Boolean> send = threads.submit(
					() -> queueManager.send(mosipQueue, "request".getBytes(), "mosip-to-abis"));
			sent.add(send.get(5, TimeUnit.SECONDS));
			return null;
		}).when(consumer).setMessageListener(any());

		queueManager.consume(mosipQueue, ADJUDICATION_QUEUE, listener());

		assertEquals(Arrays.asList(true), sent);
	}

	private void consumeTogether(MosipActiveMqImpl queueManager) throws Exception {
		CyclicBarrier start = new CyclicBarrier(2);
		List<Future<?>> stages = new ArrayList<>();
		for (String queue : Arrays.asList(ABIS_QUEUE, ADJUDICATION_QUEUE))
			stages.add(threads.submit(() -> {
				start.await(5, TimeUnit.SECONDS);
				return queueManager.consume(mosipQueue, queue, listener());
			}));
		for (Future<?> stage : stages)
			stage.get(10, TimeUnit.SECONDS);
	}

	private Session session() {
		return (Session) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] { Session.class },
				(proxy, method, args) -> {
					switch (method.getName()) {
					case "createQueue":
						waitForOverlap();
						return new ActiveMQQueue((String) args[0]);
					case "createConsumer":
						consumedQueues.add(((Queue) args[0]).getQueueName());
						return consumer;
					case "createProducer":
						return mock(MessageProducer.class);
					case "createBytesMessage":
						return mock(BytesMessage.class);
					case "toString":
						return "session";
					default:
						throw new UnsupportedOperationException(method.getName());
					}
				});
	}

	private void waitForOverlap() {
		int arrived = creatingQueue.incrementAndGet();
		long deadline = System.nanoTime() + OVERLAP_NANOS;
		while (arrived % 2 == 1 && creatingQueue.get() == arrived && System.nanoTime() < deadline)
			Thread.onSpinWait();
	}

	private static QueueListener listener() {
		return new QueueListener() {
			@Override
			public void setListener(Message message) {
			}
		};
	}
}
