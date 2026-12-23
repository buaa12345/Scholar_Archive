package asap;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class LegacyPasswordTest {
    @Test void acceptsOnlyTheMatchingLegacyDemoCredential(){
        // Synthetic interoperability fixture generated with Node scryptSync, 64 output bytes.
        String encoded="scrypt$testonly0000000000000000$"+
            "f215551dd0ce57a7441416a17b707dac71d5e4ffdec7f16b4f2040bb9c8c4971"+
            "13412287b9ce5078ce3788977187275d55bb7ff11dcab5c8c3929a39a10e75e9";
        assertTrue(LegacyPassword.verifies("Synthetic-login!23",encoded));
        assertFalse(LegacyPassword.verifies("Different",encoded));
        assertFalse(LegacyPassword.verifies("",encoded));
        assertFalse(LegacyPassword.verifies("Synthetic-login!23",encoded.substring(1)));
    }
}
