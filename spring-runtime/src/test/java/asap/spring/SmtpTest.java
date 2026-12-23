package asap.spring;

import asap.ApiError;
import org.junit.jupiter.api.Test;
import org.springframework.mail.*;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import static org.junit.jupiter.api.Assertions.*;

class SmtpTest {
    @Test void sendsOnlyToTheVerifiedAddressAndSurfacesDeliveryFailures(){
        class Outbox extends JavaMailSenderImpl {
            SimpleMailMessage sent;
            @Override public void send(SimpleMailMessage message){
                if(sent!=null)throw new MailSendException("offline failure");
                sent=message;
            }
        }
        var out=new Outbox();
        assertThrows(IllegalStateException.class,()->AsapApplication.smtp(out,""));
        assertThrows(IllegalStateException.class,()->AsapApplication.smtp(out,"a@example.invalid\r\nBcc: b@example.invalid"));
        var smtp=AsapApplication.smtp(out,"archive@example.invalid");
        smtp.send("V","test@example.invalid","123456");
        assertEquals("archive@example.invalid",out.sent.getFrom());
        assertArrayEquals(new String[]{"test@example.invalid"},out.sent.getTo());
        assertTrue(out.sent.getText().contains("123456"));
        assertEquals(503,assertThrows(ApiError.class,()->smtp.send("V2","test@example.invalid","987654")).status());
    }
}
