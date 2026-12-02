package edu.gemini.jms.activemq.broker;

import org.apache.activemq.broker.BrokerRegistry;
import org.apache.activemq.broker.BrokerService;
import org.junit.Test;

import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

public class ActiveMQBrokerComponentTest {

    @Test
    public void brokerIsStartedWhenStartBrokerReturns() {
        String name = "componentStartTest";
        ActiveMQBrokerComponent component = new ActiveMQBrokerComponent(
                false, false, name, "tcp://127.0.0.1:0", null, true, true, 0, 0, 0.1, 10, 10);
        component.startBroker();
        try {
            // GmpApp connects vm:// clients right after this call; a broker still starting races them
            BrokerService broker = BrokerRegistry.getInstance().lookup(name);
            assertNotNull("broker should be registered", broker);
            assertTrue("broker should be fully started", broker.isStarted());
        } finally {
            component.stopBroker();
        }
    }
}
