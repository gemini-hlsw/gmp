package edu.gemini.jms.activemq.provider;

import edu.gemini.jms.api.JmsArtifact;
import edu.gemini.jms.api.JmsProvider;
import edu.gemini.jms.api.JmsProviderStatusListener;
import org.junit.Test;

import javax.jms.JMSException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.Assert.*;

public class ActiveMQJMSProviderTest {
    @Test
    public void testConstruction() {
        String brokerUrl = "vm://testBroker?broker.persistent=false";
        ActiveMQJmsProvider provider = new ActiveMQJmsProvider(brokerUrl, 1000);
        provider.startConnection();

        assertNotNull(provider.getConnectionFactory());
    }

    @Test
    public void testConstructionWithPropertySubstitution() {
        String brokerUrl = "${address}?broker.persistent=false";
        System.setProperty("address", "vm://testBroker");
        ActiveMQJmsProvider provider = new ActiveMQJmsProvider(brokerUrl, 1000);
        provider.startConnection();

        assertNotNull(provider.getConnectionFactory());
    }

    @Test
    public void addStatusListener() throws InterruptedException, JMSException {
        String brokerUrl = "failover:(vm://testBroker?broker.persistent=false)";
        ActiveMQJmsProvider provider = new ActiveMQJmsProvider(brokerUrl, 1000);

        final AtomicBoolean resumed = new AtomicBoolean(false);
        final CountDownLatch latch = new CountDownLatch(1);

        provider.bindJmsStatusListener(new JmsProviderStatusListener() {
            @Override
            public void transportResumed() {
                resumed.set(true);
                latch.countDown();
            }

            @Override
            public void transportInterrupted() {
            }
        });

        assertFalse(resumed.get());

        provider.startConnection();

        latch.await(5, TimeUnit.SECONDS);

        assertTrue(resumed.get());
    }

    @Test
    public void startJmsArtifact() throws InterruptedException, JMSException {
        String brokerUrl = "failover:(vm://testBroker?broker.persistent=false)";
        ActiveMQJmsProvider provider = new ActiveMQJmsProvider(brokerUrl, 1000);

        final CountDownLatch started = new CountDownLatch(1);

        JmsArtifact jmsArtifact = new JmsArtifact() {
            @Override
            public void startJms(JmsProvider provider) throws JMSException {
                started.countDown();
            }

            @Override
            public void stopJms() {
            }
        };
        provider.bindJmsArtifact(jmsArtifact);

        assertEquals(1, started.getCount());

        provider.startConnection();

        assertTrue(started.await(30, TimeUnit.SECONDS));
    }

    @Test
    public void addJmsArtifactAfterStart() throws InterruptedException, JMSException {
        String brokerUrl = "failover:(vm://testBroker?broker.persistent=false)";
        ActiveMQJmsProvider provider = new ActiveMQJmsProvider(brokerUrl, 1000);

        final CountDownLatch started = new CountDownLatch(1);

        JmsArtifact jmsArtifact = new JmsArtifact() {
            @Override
            public void startJms(JmsProvider provider) throws JMSException {
                started.countDown();
            }

            @Override
            public void stopJms() {
            }
        };
        assertEquals(1, started.getCount());
        provider.startConnection();

        provider.bindJmsArtifact(jmsArtifact);

        assertTrue(started.await(30, TimeUnit.SECONDS));
    }

    @Test
    public void addJmsArtifactAfterStartWithException() throws InterruptedException {
        String brokerUrl = "failover:(vm://testBroker?broker.persistent=false)";
        ActiveMQJmsProvider provider = new ActiveMQJmsProvider(brokerUrl, 1000);

        final CountDownLatch called = new CountDownLatch(1);

        JmsArtifact jmsArtifact = new JmsArtifact() {
            @Override
            public void startJms(JmsProvider provider) throws JMSException {
                called.countDown();
                throw new RuntimeException();
            }

            @Override
            public void stopJms() {
            }
        };
        assertEquals(1, called.getCount());
        provider.startConnection();

        // The thrown exception should not affect this call
        provider.bindJmsArtifact(jmsArtifact);

        assertTrue(called.await(30, TimeUnit.SECONDS));
    }
}
