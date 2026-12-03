package edu.gemini.aspen.gmp.services.properties;

import org.junit.Test;

import java.util.Hashtable;

import static org.junit.Assert.assertEquals;

public class SimplePropertyHolderTest {

    @Test
    public void keepsEveryConfiguredProperty() {
        Hashtable<String, String> config = new Hashtable<>();
        for (GmpProperties p : GmpProperties.values()) {
            config.put(p.name(), "value-" + p.name());
        }

        SimplePropertyHolder holder = new SimplePropertyHolder(config);

        for (GmpProperties p : GmpProperties.values()) {
            assertEquals("value-" + p.name(), holder.getProperty(p.name()));
        }
    }

    @Test
    public void acceptsAnEmptyConfiguration() {
        SimplePropertyHolder holder = new SimplePropertyHolder(new Hashtable<String, String>());

        assertEquals(GmpProperties.GMP_HOST_NAME.getDefault(), holder.getProperty("GMP_HOST_NAME"));
    }
}
