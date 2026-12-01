package edu.gemini.aspen.testutils;

import java.lang.reflect.Modifier;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertTrue;

/**
 * Checks the equals/hashCode contract, replacing gsbase's EqualsTester.
 * a and b must be equal, c must differ from a, and d must be an unequal instance of a
 * subclass of a's class. d may be null only when that class cannot be subclassed.
 */
public final class EqualsTester {

    public EqualsTester(Object a, Object b, Object c, Object d) {
        assertNotNull("A must not be null", a);
        assertNotNull("B must not be null", b);
        assertNotNull("C must not be null", c);
        Class<?> type = a.getClass();
        assertEquals("B must be of the same class as A", type, b.getClass());
        assertEquals("C must be of the same class as A", type, c.getClass());

        assertTrue("A.equals(A)", a.equals(a));
        assertTrue("A.equals(B)", a.equals(b));
        assertTrue("B.equals(A)", b.equals(a));
        assertEquals("hashCode of A and B", a.hashCode(), b.hashCode());

        assertFalse("A.equals(C)", a.equals(c));
        assertFalse("C.equals(A)", c.equals(a));

        assertFalse("A.equals(null)", a.equals(null));

        if (d == null) {
            assertTrue("D cannot be null for non-final class " + type.getName(),
                    Modifier.isFinal(type.getModifiers()));
        } else {
            assertTrue("D must be an instance of a subclass of " + type.getName(), type.isInstance(d));
            assertNotSame("D must be a subclass, not " + type.getName(), type, d.getClass());
            assertFalse("A.equals(D)", a.equals(d));
            assertFalse("D.equals(A)", d.equals(a));
        }
    }
}
