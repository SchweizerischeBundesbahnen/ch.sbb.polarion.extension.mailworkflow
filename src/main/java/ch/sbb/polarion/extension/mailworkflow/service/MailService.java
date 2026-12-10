package ch.sbb.polarion.extension.mailworkflow.service;

import ch.sbb.polarion.extension.mailworkflow.utils.MessageConfigurator;
import com.polarion.alm.tracker.model.IWorkItem;
import com.polarion.alm.tracker.workflow.IArguments;
import com.polarion.core.config.Configuration;
import com.polarion.core.config.ISmtpConfiguration;
import lombok.Getter;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.VisibleForTesting;

import jakarta.activation.CommandMap;
import jakarta.mail.Authenticator;
import jakarta.mail.Message;
import jakarta.mail.MessagingException;
import jakarta.mail.PasswordAuthentication;
import jakarta.mail.Session;
import jakarta.mail.Transport;
import jakarta.mail.internet.MimeMessage;
import java.net.URISyntaxException;
import java.util.Locale;
import java.util.Properties;
import java.util.Set;

/**
 * Sends mail with the SMTP settings of Polarion's announcer, turned into JavaMail properties the way
 * Polarion 2612 does it for its own notifications.
 */
@Getter
public class MailService {
    private static final String ANNOUNCER_PREFIX = "announcer.";
    private static final String MAIL_PREFIX = "mail.";
    private static final String AUTH_PROPERTY = "announcer.smtp.auth";
    private static final String AUTH_TRUE = "true";
    private static final String AUTH_OAUTH2 = "oauth2";
    private static final String TIMEOUT_MILLIS = "10000";

    // Polarion reads these itself; as JavaMail properties they would be ignored, or would undo what is derived from them.
    private static final Set<String> POLARION_SMTP_SETTINGS = Set.of(
            "announcer.smtp.host", "announcer.smtp.port", "announcer.smtp.protocol", AUTH_PROPERTY,
            "announcer.smtp.user", "announcer.smtp.password", "announcer.smtp.checkServerIdentity");
    private static final String POLARION_OAUTH2_SETTINGS = "announcer.smtp.oauth2.";

    private final Properties props;
    private final Authenticator authenticator;
    private final boolean oauth2;

    public MailService() {
        this(Configuration.getInstance().smtp());
    }

    @VisibleForTesting
    MailService(@NotNull ISmtpConfiguration smtp) {
        registerMailDataContentHandlers();

        String authMode = readAuthMode();
        oauth2 = AUTH_OAUTH2.equals(authMode);

        props = new Properties();
        putIfNotNull(props, "mail.smtp.host", smtp.host());
        putIfNotNull(props, "mail.smtp.port", smtp.port());
        props.setProperty("mail.smtp.timeout", TIMEOUT_MILLIS);
        props.setProperty("mail.smtp.connectiontimeout", TIMEOUT_MILLIS);
        props.setProperty("mail.smtp.auth", String.valueOf(AUTH_TRUE.equals(authMode) || oauth2));
        props.setProperty("mail.smtp.ssl.checkserveridentity", String.valueOf(smtp.checkServerIdentity()));
        applyProtocol(props, smtp.protocol());

        // Other announcer parameters are passed on with the standard JavaMail prefix, so a configuration made before
        // Polarion 2612, such as 'announcer.smtp.starttls.enable=true', keeps working.
        int announcerPrefixLength = ANNOUNCER_PREFIX.length();
        System.getProperties().stringPropertyNames().stream()
                .filter(name -> name.startsWith(ANNOUNCER_PREFIX))
                .filter(name -> !POLARION_SMTP_SETTINGS.contains(name) && !name.startsWith(POLARION_OAUTH2_SETTINGS))
                .forEach(name -> props.setProperty(MAIL_PREFIX + name.substring(announcerPrefixLength), System.getProperty(name)));

        authenticator = AUTH_TRUE.equals(authMode) ? createAuthenticator(smtp.user(), smtp.password()) : null;
    }

    private static @NotNull String readAuthMode() {
        String value = System.getProperty(AUTH_PROPERTY);
        if (value == null) {
            return "false";
        }
        String mode = value.trim().toLowerCase(Locale.ROOT);
        return AUTH_TRUE.equals(mode) || AUTH_OAUTH2.equals(mode) ? mode : "false";
    }

    private static void applyProtocol(@NotNull Properties props, @Nullable String protocol) {
        String normalized = protocol == null ? "smtp" : protocol.toLowerCase(Locale.ROOT);
        boolean smtps = "smtps".equals(normalized);
        boolean starttls = "starttls".equals(normalized);
        props.setProperty("mail.smtp.ssl.enable", String.valueOf(smtps));
        props.setProperty("mail.smtp.starttls.enable", String.valueOf(starttls));
        props.setProperty("mail.smtp.starttls.required", String.valueOf(starttls));
    }

    private static void putIfNotNull(@NotNull Properties props, @NotNull String name, @Nullable String value) {
        if (value != null) {
            props.setProperty(name, value);
        }
    }

    private static @Nullable Authenticator createAuthenticator(@Nullable String user, @Nullable String password) {
        if (user == null || password == null) {
            return null;
        }
        return new Authenticator() {
            @Override
            protected PasswordAuthentication getPasswordAuthentication() {
                return new PasswordAuthentication(user, password);
            }
        };
    }

    public void sendWorkflowMessage(IWorkItem workItem, IArguments arguments) throws MessagingException, URISyntaxException {
        if (oauth2) {
            throw new MessagingException("SMTP OAuth2 authentication (announcer.smtp.auth=oauth2) is not supported by the mail workflow");
        }
        MimeMessage message = new MimeMessage(Session.getInstance(props, authenticator));
        send(MessageConfigurator.configureWorkflowMessage(message, workItem, arguments));
    }

    public void send(Message message) throws MessagingException {
        // We rely on the jakarta.mail bundle provided by Polarion's OSGi runtime (declared as a Require-Bundle of this
        // extension), so the message is sent directly without re-defining the context class loader to our own classpath.
        Transport.send(message, message.getAllRecipients());
    }

    // Polarion 2606 has no Jakarta Activation SPI implementation, so JAF can't discover Angus Mail's content handlers
    // on its own (see MailDataContentHandlerCommandMap). We register them once by wrapping the default command map.
    @VisibleForTesting
    static void registerMailDataContentHandlers() {
        CommandMap current = CommandMap.getDefaultCommandMap();
        if (!(current instanceof MailDataContentHandlerCommandMap)) {
            CommandMap.setDefaultCommandMap(new MailDataContentHandlerCommandMap(current));
        }
    }
}
