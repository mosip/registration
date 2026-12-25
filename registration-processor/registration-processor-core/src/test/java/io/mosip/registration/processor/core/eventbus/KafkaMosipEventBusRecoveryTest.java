package io.mosip.registration.processor.core.eventbus;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.common.KafkaException;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.powermock.api.mockito.PowerMockito;
import org.powermock.core.classloader.annotations.PowerMockIgnore;
import org.powermock.core.classloader.annotations.PrepareForTest;
import org.powermock.modules.junit4.PowerMockRunner;

import brave.Tracing;
import io.mosip.registration.processor.core.abstractverticle.EventDTO;
import io.mosip.registration.processor.core.abstractverticle.MessageBusAddress;
import io.mosip.registration.processor.core.abstractverticle.MessageDTO;
import io.mosip.registration.processor.core.cache.CaffeineCacheManager;
import io.mosip.registration.processor.core.spi.eventbus.EventHandler;
import io.mosip.registration.processor.core.tracing.EventTracingHandler;
import io.vertx.core.AsyncResult;
import io.vertx.core.Future;
import io.vertx.core.Handler;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonObject;
import io.vertx.kafka.client.common.TopicPartition;
import io.vertx.kafka.client.consumer.KafkaConsumer;
import io.vertx.kafka.client.consumer.KafkaConsumerRecords;
import io.vertx.kafka.client.consumer.impl.KafkaConsumerRecordsImpl;
import io.vertx.kafka.client.producer.KafkaProducer;

@RunWith(PowerMockRunner.class)
@PowerMockIgnore({ "javax.management.*", "javax.net.ssl.*", "com.sun.org.apache.xerces.*",
	"javax.xml.*", "org.xml.*" })
@PrepareForTest({ KafkaConsumer.class, KafkaProducer.class })
public class KafkaMosipEventBusRecoveryTest {

	private static final int POLL_FREQUENCY = 60000;
	private static final String TOPIC = MessageBusAddress.PACKET_VALIDATOR_BUS_IN.getAddress();

	@Mock
	private KafkaConsumer<String, String> kafkaConsumer;

	@Mock
	private KafkaProducer<String, String> kafkaProducer;

	@Mock
	private CaffeineCacheManager caffeineCacheManager;

	private Vertx vertx;
	private EventTracingHandler eventTracingHandler;

	@Before
	public void setUp() {
		vertx = mock(Vertx.class);
		PowerMockito.mockStatic(KafkaConsumer.class);
		PowerMockito.mockStatic(KafkaProducer.class);
		when(KafkaConsumer.<String, String>create(any(), anyMap())).thenReturn(kafkaConsumer);
		when(KafkaProducer.<String, String>create(any(), anyMap())).thenReturn(kafkaProducer);
		eventTracingHandler = new EventTracingHandler(Tracing.newBuilder().build(), "kafka");

		answerWith(Future.succeededFuture()).when(kafkaConsumer).pause(any(TopicPartition.class), any());
		answerWith(Future.succeededFuture()).when(kafkaConsumer).resume(any(TopicPartition.class), any());
		answerWith(Future.succeededFuture()).when(kafkaConsumer).seek(any(TopicPartition.class), anyLong(), any());
		answerWith(Future.succeededFuture()).when(kafkaConsumer).commit(anyMap(), any());
	}

	@Test
	public void failedPollStillSchedulesTheNextPoll() {
		KafkaMosipEventBus bus = newBus("single");
		doAnswer(invocation -> {
			Handler<AsyncResult<KafkaConsumerRecords<String, String>>> handler = invocation.getArgument(1);
			handler.handle(Future.failedFuture(new KafkaException("broker unavailable")));
			return null;
		}).when(kafkaConsumer).poll(anyLong(), any());

		try {
			bus.consume(MessageBusAddress.PACKET_VALIDATOR_BUS_IN, succeedingHandler(-1));
		} catch (RuntimeException e) {
			fail("a failed poll escaped the poll handler: " + e);
		}

		ArgumentCaptor<Handler<Long>> timer = timerCaptor();
		verify(vertx).setTimer(eq((long) POLL_FREQUENCY), timer.capture());
		timer.getValue().handle(1L);
		verify(kafkaConsumer, times(2)).poll(anyLong(), any());
	}

	@Test
	public void singleCommitResumesAndRewindsWhenARecordFails() {
		KafkaMosipEventBus bus = newBus("single");
		pollReturns(records(3));

		bus.consume(MessageBusAddress.PACKET_VALIDATOR_BUS_IN, succeedingHandler(1));

		verify(kafkaConsumer).seek(any(TopicPartition.class), eq(1L), any());
		verify(kafkaConsumer).resume(any(TopicPartition.class), any());
		verify(kafkaConsumer, times(1)).commit(anyMap(), any());
	}

	@Test
	public void batchCommitResumesAndRewindsWhenARecordFails() {
		KafkaMosipEventBus bus = newBus("batch");
		pollReturns(records(3));

		bus.consume(MessageBusAddress.PACKET_VALIDATOR_BUS_IN, succeedingHandler(1));

		verify(kafkaConsumer).seek(any(TopicPartition.class), eq(0L), any());
		verify(kafkaConsumer).resume(any(TopicPartition.class), any());
		verify(kafkaConsumer, never()).commit(anyMap(), any());
		verify(caffeineCacheManager).removeFromCache(rid(1));
		verify(caffeineCacheManager, never()).removeFromCache(rid(0));
	}

	@Test
	public void batchCommitResumesAndRewindsWhenTheCommitFails() {
		KafkaMosipEventBus bus = newBus("batch");
		pollReturns(records(3));
		answerWith(Future.failedFuture("commit rejected")).when(kafkaConsumer).commit(anyMap(), any());

		bus.consume(MessageBusAddress.PACKET_VALIDATOR_BUS_IN, succeedingHandler(-1));

		verify(kafkaConsumer).seek(any(TopicPartition.class), eq(0L), any());
		verify(kafkaConsumer).resume(any(TopicPartition.class), any());
	}

	@Test
	public void successfulBatchIsCommittedAndResumedWithoutRewind() {
		KafkaMosipEventBus bus = newBus("batch");
		pollReturns(records(3));

		bus.consume(MessageBusAddress.PACKET_VALIDATOR_BUS_IN, succeedingHandler(-1));

		verify(kafkaConsumer).commit(anyMap(), any());
		verify(kafkaConsumer).resume(any(TopicPartition.class), any());
		verify(kafkaConsumer, never()).seek(any(TopicPartition.class), anyLong(), any());
	}

	@Test
	public void should_removeFailedKey_when_batchRecordIsUnreadable() {
		KafkaMosipEventBus bus = newBus("batch");
		pollReturns(recordsWithUnreadable(3, 1));
		List<String> handled = new ArrayList<>();

		bus.consume(MessageBusAddress.PACKET_VALIDATOR_BUS_IN, recordingHandler(handled));

		assertEquals(Arrays.asList(rid(0), rid(2)), handled);
		verify(caffeineCacheManager).removeFromCache(rid(1));
		verify(kafkaConsumer).seek(any(TopicPartition.class), eq(0L), any());
		verify(kafkaConsumer).resume(any(TopicPartition.class), any());
		verify(kafkaConsumer, never()).commit(anyMap(), any());
	}

	@Test
	public void should_waitBeforeRewinding_when_batchRecordsArePending() {
		KafkaMosipEventBus bus = newBus("batch");
		pollReturns(records(2));
		List<Handler<AsyncResult<MessageDTO>>> replies = new ArrayList<>();
		EventHandler<EventDTO, Handler<AsyncResult<MessageDTO>>> handler = (event, reply) -> replies.add(reply);

		bus.consume(MessageBusAddress.PACKET_VALIDATOR_BUS_IN, handler);

		replies.get(0).handle(Future.failedFuture(new RuntimeException("stage failed")));
		verify(kafkaConsumer, never()).seek(any(TopicPartition.class), anyLong(), any());
		verify(kafkaConsumer, never()).resume(any(TopicPartition.class), any());

		replies.get(1).handle(Future.failedFuture(new RuntimeException("stage failed")));
		verify(caffeineCacheManager).removeFromCache(rid(1));
		verify(kafkaConsumer).seek(any(TopicPartition.class), eq(0L), any());
		verify(kafkaConsumer).resume(any(TopicPartition.class), any());
	}

	@Test
	public void should_processRemainingRecords_when_autoCommitRecordIsUnreadable() {
		KafkaMosipEventBus bus = newBus("auto");
		pollReturns(recordsWithUnreadable(3, 1));
		List<String> handled = new ArrayList<>();

		bus.consume(MessageBusAddress.PACKET_VALIDATOR_BUS_IN, recordingHandler(handled));

		assertEquals(Arrays.asList(rid(0), rid(2)), handled);
	}

	private static EventHandler<EventDTO, Handler<AsyncResult<MessageDTO>>> recordingHandler(List<String> handled) {
		return (event, reply) -> {
			handled.add(event.getBody().getString("rid"));
			reply.handle(Future.succeededFuture(event.getBody().mapTo(MessageDTO.class)));
		};
	}

	private KafkaMosipEventBus newBus(String commitType) {
		return new KafkaMosipEventBus(vertx, "localhost:9091", "group_1", commitType, "100", "30000",
				POLL_FREQUENCY, eventTracingHandler, caffeineCacheManager);
	}

	private void pollReturns(KafkaConsumerRecords<String, String> records) {
		doAnswer(invocation -> {
			Handler<AsyncResult<KafkaConsumerRecords<String, String>>> handler = invocation.getArgument(1);
			handler.handle(Future.succeededFuture(records));
			return null;
		}).when(kafkaConsumer).poll(anyLong(), any());
	}

	@SuppressWarnings("unchecked")
	private EventHandler<EventDTO, Handler<AsyncResult<MessageDTO>>> succeedingHandler(int failingOffset) {
		EventHandler<EventDTO, Handler<AsyncResult<MessageDTO>>> handler = mock(EventHandler.class);
		doAnswer(invocation -> {
			JsonObject body = ((EventDTO) invocation.getArgument(0)).getBody();
			Handler<AsyncResult<MessageDTO>> reply = invocation.getArgument(1);
			if (body.getString("rid").equals(rid(failingOffset)))
				reply.handle(Future.failedFuture(new RuntimeException("stage failed")));
			else
				reply.handle(Future.succeededFuture(body.mapTo(MessageDTO.class)));
			return null;
		}).when(handler).handle(any(), any());
		return handler;
	}

	private static String rid(int offset) {
		return "1000" + offset;
	}

	private static KafkaConsumerRecords<String, String> records(int count) {
		return recordsWithUnreadable(count, -1);
	}

	private static KafkaConsumerRecords<String, String> recordsWithUnreadable(int count, int unreadableOffset) {
		List<ConsumerRecord<String, String>> list = new ArrayList<>();
		for (int i = 0; i < count; i++)
			list.add(new ConsumerRecord<>(TOPIC, 0, i, rid(i), i == unreadableOffset ? "not json"
					: "{\"rid\":\"" + rid(i) + "\", \"reg_type\": \"NEW\" }"));
		Map<org.apache.kafka.common.TopicPartition, List<ConsumerRecord<String, String>>> byPartition = new HashMap<>();
		byPartition.put(new org.apache.kafka.common.TopicPartition(TOPIC, 0), list);
		return new KafkaConsumerRecordsImpl<>(new ConsumerRecords<>(byPartition));
	}

	private static org.mockito.stubbing.Stubber answerWith(AsyncResult<?> result) {
		return doAnswer(invocation -> {
			Object last = invocation.getArgument(invocation.getArguments().length - 1);
			@SuppressWarnings("unchecked")
			Handler<AsyncResult<?>> handler = (Handler<AsyncResult<?>>) last;
			handler.handle(result);
			return null;
		});
	}

	@SuppressWarnings({ "unchecked", "rawtypes" })
	private static ArgumentCaptor<Handler<Long>> timerCaptor() {
		return (ArgumentCaptor) ArgumentCaptor.forClass(Handler.class);
	}
}
