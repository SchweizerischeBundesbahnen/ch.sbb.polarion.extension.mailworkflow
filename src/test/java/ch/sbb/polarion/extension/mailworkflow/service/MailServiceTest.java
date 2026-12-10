package ch.sbb.polarion.extension.mailworkflow.service;

import ch.sbb.polarion.extension.generic.util.PObjectListStub;
import com.polarion.alm.projects.model.IUser;
import com.polarion.alm.tracker.model.IWorkItem;
import com.polarion.alm.tracker.workflow.IArguments;
import com.polarion.core.config.ISmtpConfiguration;
import lombok.SneakyThrows;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.MockedStatic;

import jakarta.activation.CommandMap;
import jakarta.mail.Authenticator;
import jakarta.mail.MessagingException;
import jakarta.mail.PasswordAuthentication;
import jakarta.mail.Transport;
import java.lang.reflect.Method;
import java.util.Date;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class MailServiceTest {

    // Fixed instant instead of the system clock, so tests are deterministic.
    private static final Date FIXED_DUE_DATE = new Date(1_717_200_000_000L);

    private static final String[] LEGACY_PROPERTIES = {
            "announcer.smtp.starttls.enable", "announcer.smtp.ssl.trust", "announcer.smtp.protocol",
            "announcer.smtp.auth", "announcer.smtp.checkServerIdentity", "announcer.smtp.host",
            "announcer.smtp.port", "announcer.smtp.user", "announcer.smtp.password",
            "announcer.smtp.oauth2.clientId", "announcers.some.param"
    };

    @AfterEach
    void clearSystemProperties() {
        for (String property : LEGACY_PROPERTIES) {
            System.clearProperty(property);
        }
    }

    @Test
    void testRegistersMailDataContentHandlerCommandMap() {
        // Loading/constructing MailService must install the command map that resolves Angus Mail content handlers,
        // since Polarion 2606 lacks the Jakarta Activation SPI implementation needed for mailcap-based discovery.
        new MailService(smtp("smtp", "false"));
        assertInstanceOf(MailDataContentHandlerCommandMap.class, CommandMap.getDefaultCommandMap());

        // Idempotent: registering again must not wrap our command map into another one.
        CommandMap afterFirst = CommandMap.getDefaultCommandMap();
        MailService.registerMailDataContentHandlers();
        assertSame(afterFirst, CommandMap.getDefaultCommandMap());
    }

    @Test
    void testConnectionSettings() {
        Properties props = new MailService(smtp("smtp", "false")).getProps();

        assertEquals("smtp.company.com", props.getProperty("mail.smtp.host"));
        assertEquals("2525", props.getProperty("mail.smtp.port"));
        assertEquals("10000", props.getProperty("mail.smtp.timeout"));
        assertEquals("10000", props.getProperty("mail.smtp.connectiontimeout"));
        assertEquals("true", props.getProperty("mail.smtp.ssl.checkserveridentity"));
    }

    @ParameterizedTest
    @CsvSource({
            "smtp,     false, false, false",
            "starttls, false, true,  true",
            "smtps,    true,  false, false",
            "STARTTLS, false, true,  true"
    })
    void testProtocol(String protocol, String sslEnable, String starttlsEnable, String starttlsRequired) {
        Properties props = new MailService(smtp(protocol, "false")).getProps();

        assertEquals(sslEnable, props.getProperty("mail.smtp.ssl.enable"));
        assertEquals(starttlsEnable, props.getProperty("mail.smtp.starttls.enable"));
        assertEquals(starttlsRequired, props.getProperty("mail.smtp.starttls.required"));
    }

    @Test
    void testServerIdentityCheckCanBeTurnedOff() {
        ISmtpConfiguration smtp = smtp("smtps", "false");
        when(smtp.checkServerIdentity()).thenReturn(false);

        assertEquals("false", new MailService(smtp).getProps().getProperty("mail.smtp.ssl.checkserveridentity"));
    }

    @Test
    @SneakyThrows
    void testPasswordAuthentication() {
        MailService mailService = new MailService(smtp("starttls", "true"));

        assertEquals("true", mailService.getProps().getProperty("mail.smtp.auth"));
        PasswordAuthentication passwordAuthentication = passwordAuthentication(mailService.getAuthenticator());
        assertEquals("user42", passwordAuthentication.getUserName());
        assertEquals("password42", passwordAuthentication.getPassword());
    }

    @Test
    void testNoAuthentication() {
        MailService mailService = new MailService(smtp("smtp", "false"));

        assertEquals("false", mailService.getProps().getProperty("mail.smtp.auth"));
        assertNull(mailService.getAuthenticator());
    }

    @Test
    void testPartialUserData() {
        ISmtpConfiguration withoutUser = smtp("smtp", "true");
        when(withoutUser.user()).thenReturn(null);
        assertNull(new MailService(withoutUser).getAuthenticator());

        ISmtpConfiguration withoutPassword = smtp("smtp", "true");
        when(withoutPassword.password()).thenReturn(null);
        assertNull(new MailService(withoutPassword).getAuthenticator());
    }

    @Test
    void testLegacyAnnouncerPropertiesStillApply() {
        // A server configured before Polarion 2612 enables STARTTLS with the plain JavaMail property
        System.setProperty("announcer.smtp.starttls.enable", "true");
        System.setProperty("announcer.smtp.ssl.trust", "smtp.company.com");
        System.setProperty("announcers.some.param", "someValue");

        Properties props = new MailService(smtp("smtp", "false")).getProps();

        assertEquals("true", props.getProperty("mail.smtp.starttls.enable"));
        assertEquals("smtp.company.com", props.getProperty("mail.smtp.ssl.trust"));
        assertFalse(props.containsKey("mails.some.param"));
        assertFalse(props.containsKey("mail.some.param"));
    }

    @Test
    void testPolarionSettingsAreNotCopiedAsJavaMailProperties() {
        System.setProperty("announcer.smtp.protocol", "starttls");
        System.setProperty("announcer.smtp.checkServerIdentity", "false");
        System.setProperty("announcer.smtp.host", "legacy.company.com");
        System.setProperty("announcer.smtp.oauth2.clientId", "client");

        Properties props = new MailService(smtp("starttls", "true")).getProps();

        assertEquals("true", props.getProperty("mail.smtp.auth"));
        assertEquals("smtp.company.com", props.getProperty("mail.smtp.host"));
        assertEquals("true", props.getProperty("mail.smtp.ssl.checkserveridentity"));
        assertFalse(props.containsKey("mail.smtp.protocol"));
        assertFalse(props.containsKey("mail.smtp.checkServerIdentity"));
        assertFalse(props.containsKey("mail.smtp.oauth2.clientId"));
    }

    @ParameterizedTest
    @CsvSource({
            "' TRUE ', true",
            "Basic,    false"
    })
    void testAuthModeIsParsedLikePolarion(String auth, String smtpAuth) {
        assertEquals(smtpAuth, new MailService(smtp("smtp", auth)).getProps().getProperty("mail.smtp.auth"));
    }

    @Test
    void testOAuth2IsRefused() {
        IWorkItem workItem = mockWorkItem();
        IArguments arguments = mockArguments();
        MailService mailService = new MailService(smtp("starttls", "oauth2"));

        try (MockedStatic<Transport> mockTransport = mockStatic(Transport.class)) {
            MessagingException exception = assertThrows(MessagingException.class, () -> mailService.sendWorkflowMessage(workItem, arguments));
            assertTrue(exception.getMessage().contains("OAuth2"));
            mockTransport.verifyNoInteractions();
        }
    }

    @Test
    @SneakyThrows
    void testSendWorkflowMessage() {
        IWorkItem workItem = mockWorkItem();
        IArguments arguments = mockArguments();

        try (MockedStatic<Transport> mockTransport = mockStatic(Transport.class)) {
            mockTransport.when(() -> Transport.send(any(), any())).thenAnswer(invocation -> null);
            new MailService(smtp("smtp", "false")).sendWorkflowMessage(workItem, arguments);
            mockTransport.verify(() -> Transport.send(any(), any()), times(1));
        }
    }

    @Test
    void testSendWorkflowMessageWithTransportException() {
        IWorkItem workItem = mockWorkItem();
        IArguments arguments = mockArguments();

        try (MockedStatic<Transport> mockTransport = mockStatic(Transport.class)) {
            mockTransport.when(() -> Transport.send(any(), any())).thenThrow(new RuntimeException("Transport error"));
            MailService mailService = new MailService(smtp("smtp", "false"));
            assertThrows(RuntimeException.class, () -> mailService.sendWorkflowMessage(workItem, arguments));
        }
    }

    private ISmtpConfiguration smtp(String protocol, String auth) {
        System.setProperty("announcer.smtp.auth", auth);
        ISmtpConfiguration smtp = mock(ISmtpConfiguration.class);
        when(smtp.host()).thenReturn("smtp.company.com");
        when(smtp.port()).thenReturn("2525");
        when(smtp.protocol()).thenReturn(protocol);
        when(smtp.checkServerIdentity()).thenReturn(true);
        when(smtp.user()).thenReturn("user42");
        when(smtp.password()).thenReturn("password42");
        return smtp;
    }

    @SneakyThrows
    private PasswordAuthentication passwordAuthentication(Authenticator authenticator) {
        assertNotNull(authenticator);
        Method getPasswordAuthentication = Authenticator.class.getDeclaredMethod("getPasswordAuthentication");
        getPasswordAuthentication.setAccessible(true);
        return (PasswordAuthentication) getPasswordAuthentication.invoke(authenticator);
    }

    private IWorkItem mockWorkItem() {
        IWorkItem workItem = mock(IWorkItem.class);
        when(workItem.getValue("dueDate")).thenReturn(FIXED_DUE_DATE);
        when(workItem.getId()).thenReturn("WI-1");

        PObjectListStub<IUser> assignees = new PObjectListStub<>();
        IUser user = mock(IUser.class);
        when(user.getEmail()).thenReturn("recipient@company.com");
        assignees.add(user);
        when(workItem.getAssignees()).thenReturn(assignees);
        return workItem;
    }

    private IArguments mockArguments() {
        IArguments arguments = mock(IArguments.class);
        when(arguments.getAsString("sender")).thenReturn("sender@company.com");
        when(arguments.getAsString(eq("recipientsField"), anyString())).thenReturn("assignees");
        when(arguments.getAsString(eq("dateField"), anyString())).thenReturn("dueDate");
        when(arguments.getAsString(eq("emailSubject"), anyString())).thenReturn("Deadline Reminder");
        return arguments;
    }
}
