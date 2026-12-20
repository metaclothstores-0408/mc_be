package com.metacloth.service;

import com.metacloth.config.AppProperties;
import jakarta.annotation.PostConstruct;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeMessage;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.mail.javamail.MimeMessageHelper;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.text.NumberFormat;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.*;

@Slf4j
@Service
@RequiredArgsConstructor
public class EmailService {

    private final AppProperties properties;

    public static final long DEFAULT_MAX_ATTACHMENT_BYTES = 16L * 1024L * 1024L; // 16 MB binary (~21.3 MB base64)
    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    private static final DateTimeFormatter IST_FMT = DateTimeFormatter.ofPattern("dd MMM yyyy, hh:mm a 'IST'");

    private JavaMailSenderImpl mailSender;
    private boolean enabled = true;
    private boolean configured = false;
    private String fromAddress;
    private String fromName;
    private String[] orderNotificationEmails = new String[0];
    private long maxAttachmentBytes = DEFAULT_MAX_ATTACHMENT_BYTES;
    private boolean attachImages = false;
    private volatile String lastError;

    public record EmailAttachment(String filename, byte[] bytes, String contentType) {}

    public record OrderItemSnapshot(
            Long itemId,
            String productName,
            String garmentType,
            String color,
            String size,
            int quantity,
            BigDecimal unitPrice,
            String printConfigJson,
            String previewRenderUrl
    ) {}

    public record OrderProductionSnapshot(
            Long orderId,
            String orderNumber,
            BigDecimal totalAmount,
            String shippingName,
            String shippingPhone,
            String shippingAddressLine,
            String city,
            String postalCode,
            String razorpayOrderId,
            String razorpayPaymentId,
            OffsetDateTime createdAt,
            List<OrderItemSnapshot> items
    ) {
        public boolean isPaymentConfirmed() {
            return razorpayPaymentId != null && !razorpayPaymentId.isBlank();
        }
    }

    public record ProductionEmailItem(
            OrderItemSnapshot item,
            String dtfStatus, // READY | ORIGINAL_ONLY | FAILED
            String dtfDownloadUrl,
            String originalAssetUrl,
            String originalFilename,
            String sheetPreset,
            Double printWidthInches,
            Double collarDistanceInches,
            String printPlacement,
            String stripColorHex,
            Integer stripSensitivity,
            Integer halftoneDensity,
            String errorMessage,
            byte[] dtfPngBytes,
            String dtfFilename,
            byte[] originalBytes,
            String originalAttachmentFilename,
            String originalContentType
    ) {}

    @PostConstruct
    public void init() {
        try {
            AppProperties.Mail mailCfg = properties.mail();
            Map<String, String> dotEnv = readDotEnvFile();

            this.enabled = mailCfg == null || mailCfg.enabled();
            String envEnabled = firstNonBlank(System.getProperty("SMTP_ENABLED"), System.getenv("SMTP_ENABLED"), dotEnv.get("SMTP_ENABLED"));
            if (envEnabled != null && !envEnabled.isBlank()) {
                this.enabled = Boolean.parseBoolean(envEnabled.trim());
            }

            String host = firstNonBlank(
                    mailCfg != null ? mailCfg.host() : null,
                    System.getProperty("SMTP_HOST"),
                    System.getenv("SMTP_HOST"),
                    dotEnv.get("SMTP_HOST"),
                    "smtp.gmail.com"
            );

            int port = (mailCfg != null && mailCfg.port() > 0) ? mailCfg.port() : 587;
            String envPort = firstNonBlank(System.getProperty("SMTP_PORT"), System.getenv("SMTP_PORT"), dotEnv.get("SMTP_PORT"));
            if (envPort != null && !envPort.isBlank()) {
                try { port = Integer.parseInt(envPort.trim()); } catch (NumberFormatException ignored) {}
            }

            String username = firstNonBlank(
                    mailCfg != null ? mailCfg.username() : null,
                    System.getProperty("SMTP_USERNAME"),
                    System.getenv("SMTP_USERNAME"),
                    dotEnv.get("SMTP_USERNAME")
            );

            String password = firstNonBlank(
                    mailCfg != null ? mailCfg.password() : null,
                    System.getProperty("SMTP_PASSWORD"),
                    System.getenv("SMTP_PASSWORD"),
                    dotEnv.get("SMTP_PASSWORD")
            );
            if (password != null) {
                // Google 16-char App Passwords are often copied with spaces
                password = password.replaceAll("\\s+", "");
            }

            this.fromAddress = firstNonBlank(
                    mailCfg != null ? mailCfg.from() : null,
                    System.getProperty("SMTP_FROM"),
                    System.getenv("SMTP_FROM"),
                    dotEnv.get("SMTP_FROM"),
                    username
            );

            this.fromName = firstNonBlank(
                    mailCfg != null ? mailCfg.fromName() : null,
                    System.getProperty("SMTP_FROM_NAME"),
                    System.getenv("SMTP_FROM_NAME"),
                    dotEnv.get("SMTP_FROM_NAME"),
                    "SHADE 01 Hub"
            );

            // Strictly decoupled from ADMIN_EMAILS so granting admin access never leaks order/artwork emails
            String notifyRaw = firstNonBlank(
                    mailCfg != null ? mailCfg.orderNotificationEmails() : null,
                    System.getProperty("ORDER_NOTIFICATION_EMAILS"),
                    System.getenv("ORDER_NOTIFICATION_EMAILS"),
                    dotEnv.get("ORDER_NOTIFICATION_EMAILS")
            );
            if (notifyRaw != null && !notifyRaw.isBlank()) {
                this.orderNotificationEmails = Arrays.stream(notifyRaw.split(","))
                        .map(String::trim)
                        .filter(s -> !s.isBlank())
                        .distinct()
                        .toArray(String[]::new);
            }

            if (mailCfg != null && mailCfg.maxAttachmentBytes() > 0) {
                this.maxAttachmentBytes = mailCfg.maxAttachmentBytes();
            }
            this.attachImages = mailCfg != null && mailCfg.attachImages();
            String envAttach = firstNonBlank(System.getProperty("SMTP_ATTACH_IMAGES"), System.getenv("SMTP_ATTACH_IMAGES"), dotEnv.get("SMTP_ATTACH_IMAGES"));
            if (envAttach != null && !envAttach.isBlank()) {
                this.attachImages = Boolean.parseBoolean(envAttach.trim());
            }

            if (!enabled) {
                log.info("SMTP email notifications are disabled (SMTP_ENABLED=false).");
                return;
            }
            if (username == null || username.isBlank() || password == null || password.isBlank()) {
                log.warn("SMTP credentials missing (SMTP_USERNAME/SMTP_PASSWORD). Email notifications are disabled until configured.");
                return;
            }

            JavaMailSenderImpl sender = new JavaMailSenderImpl();
            sender.setHost(host.trim());
            sender.setPort(port);
            sender.setUsername(username.trim());
            sender.setPassword(password);
            sender.setDefaultEncoding(StandardCharsets.UTF_8.name());

            Properties javaMailProps = sender.getJavaMailProperties();
            javaMailProps.put("mail.transport.protocol", "smtp");
            javaMailProps.put("mail.smtp.auth", "true");
            javaMailProps.put("mail.smtp.starttls.enable", "true");
            javaMailProps.put("mail.smtp.starttls.required", "true");
            javaMailProps.put("mail.smtp.connectiontimeout", "10000");
            javaMailProps.put("mail.smtp.timeout", "15000");
            javaMailProps.put("mail.smtp.writetimeout", "15000");
            javaMailProps.put("mail.smtp.ssl.trust", host.trim());

            this.mailSender = sender;
            this.configured = true;
            log.info("SMTP mail sender initialized ({}:{}, from={}, orderNotificationRecipients={})",
                    host.trim(), port, fromAddress, Arrays.toString(orderNotificationEmails));
        } catch (Exception e) {
            log.error("Failed to initialize SMTP EmailService: {}", e.getMessage(), e);
        }
    }

    public boolean isConfigured() {
        return enabled && configured && mailSender != null;
    }

    public String[] getOrderNotificationEmails() {
        return orderNotificationEmails.clone();
    }

    public String getFromAddress() {
        return fromAddress;
    }

    public String getLastError() {
        return lastError;
    }

    /**
     * Reusable HTML email sender (for admin alerts now and customer notifications later).
     */
    public boolean sendEmail(String[] to, String subject, String htmlBody, List<EmailAttachment> attachments) {
        if (!isConfigured()) {
            log.warn("SMTP not configured; skipping email '{}'", subject);
            return false;
        }
        if (to == null || to.length == 0) {
            log.warn("No recipients provided; skipping email '{}'", subject);
            return false;
        }

        try {
            boolean hasAttachments = attachments != null && attachments.stream().anyMatch(a -> a != null && a.bytes() != null && a.bytes().length > 0);
            MimeMessage message = mailSender.createMimeMessage();
            MimeMessageHelper helper = new MimeMessageHelper(message, hasAttachments, StandardCharsets.UTF_8.name());
            helper.setFrom(new InternetAddress(fromAddress, fromName, StandardCharsets.UTF_8.name()));
            helper.setTo(to);
            helper.setSubject(subject);
            helper.setText(htmlBody, true);

            if (hasAttachments) {
                for (EmailAttachment att : attachments) {
                    if (att == null || att.bytes() == null || att.bytes().length == 0) continue;
                    String safeName = sanitizeFilename(att.filename());
                    String ct = (att.contentType() != null && !att.contentType().isBlank()) ? att.contentType() : "application/octet-stream";
                    helper.addAttachment(safeName, new ByteArrayResource(att.bytes()), ct);
                }
            }

            mailSender.send(message);
            this.lastError = null;
            log.info("Email sent successfully: subject='{}', to={}, attachments={}",
                    subject, Arrays.toString(to), attachments != null ? attachments.size() : 0);
            return true;
        } catch (Exception e) {
            this.lastError = e.getClass().getSimpleName() + ": " + e.getMessage();
            log.error("Failed to send email '{}': {}", subject, e.getMessage(), e);
            return false;
        }
    }

    /**
     * Sends a quick verification email to test SMTP connectivity & credentials.
     */
    public boolean sendAdminTestEmail(String targetEmail) {
        String[] recipients = (targetEmail != null && !targetEmail.isBlank())
                ? new String[]{targetEmail.trim()}
                : orderNotificationEmails;
        String nowIst = OffsetDateTime.now(IST).format(IST_FMT);
        String html = """
                <div style="font-family:Arial,Helvetica,sans-serif;background:#0b0b0c;color:#f4f4f5;padding:32px;border-radius:12px;">
                  <div style="max-width:560px;margin:0 auto;background:#141417;border:1px solid #27272a;border-radius:12px;padding:24px;">
                    <p style="margin:0;font-size:11px;letter-spacing:3px;text-transform:uppercase;color:#a1a1aa;">SHADE // 01 · Tirupur Atelier</p>
                    <h2 style="margin:12px 0 8px;color:#ffffff;">SMTP Connection Verified</h2>
                    <p style="margin:0;color:#d4d4d8;font-size:14px;line-height:1.6;">
                      Your production order notification channel is active and ready. When a Razorpay payment succeeds,
                      the admin print room will automatically receive the lossless artwork, DTF print specifications, and courier shipping label.
                    </p>
                    <hr style="border:none;border-top:1px solid #27272a;margin:20px 0;"/>
                    <p style="margin:0;font-size:12px;color:#71717a;">Verified at: %s</p>
                  </div>
                </div>
                """.formatted(escapeHtml(nowIst));
        return sendEmail(recipients, "SHADE 01 SMTP Verification Successful", html, List.of());
    }

    /**
     * Sends the Tirupur DTF production work-order & courier packing slip with lossless artwork attachments/links.
     */
    public boolean sendAdminOrderProductionEmail(OrderProductionSnapshot order, List<ProductionEmailItem> items) {
        if (!isConfigured()) {
            log.warn("SMTP not configured; skipping admin production email for order {}", order.orderNumber());
            return false;
        }
        if (orderNotificationEmails == null || orderNotificationEmails.length == 0) {
            log.warn("ORDER_NOTIFICATION_EMAILS not configured; skipping production email for order {}", order.orderNumber());
            return false;
        }

        // By default send lightweight HTML with direct lossless R2 links + visual previews (no bulky attachments).
        // Set SMTP_ATTACH_IMAGES=true to also attach raw image bytes.
        List<EmailAttachment> attachments = new ArrayList<>();
        Map<Long, List<String>> attachedNotes = new HashMap<>();
        Map<Long, List<String>> oversizedNotes = new HashMap<>();
        long totalBytes = 0L;

        if (attachImages) {
            for (ProductionEmailItem pItem : items) {
                Long itemId = pItem.item().itemId();
                List<String> attached = new ArrayList<>();
                List<String> oversized = new ArrayList<>();

                if (pItem.dtfPngBytes() != null && pItem.dtfPngBytes().length > 0) {
                    long size = pItem.dtfPngBytes().length;
                    if (totalBytes + size <= maxAttachmentBytes) {
                        String fname = firstNonBlank(pItem.dtfFilename(), order.orderNumber() + "_item" + itemId + "_300dpi.png");
                        attachments.add(new EmailAttachment(fname, pItem.dtfPngBytes(), "image/png"));
                        totalBytes += size;
                        attached.add(fname + " (" + formatMb(size) + ")");
                    } else {
                        oversized.add("300 DPI print file (" + formatMb(size) + ") exceeds email attachment limit — use the link above.");
                    }
                }

                if (pItem.originalBytes() != null && pItem.originalBytes().length > 0) {
                    long size = pItem.originalBytes().length;
                    if (totalBytes + size <= maxAttachmentBytes) {
                        String ct = firstNonBlank(pItem.originalContentType(), "image/png");
                        String fname = firstNonBlank(pItem.originalAttachmentFilename(), order.orderNumber() + "_item" + itemId + "_original.png");
                        attachments.add(new EmailAttachment(fname, pItem.originalBytes(), ct));
                        totalBytes += size;
                        attached.add(fname + " (" + formatMb(size) + ")");
                    } else {
                        oversized.add("Original artwork (" + formatMb(size) + ") exceeds email attachment limit — use the link above.");
                    }
                }

                attachedNotes.put(itemId, attached);
                oversizedNotes.put(itemId, oversized);
            }
        }

        String subjectPrefix = order.isPaymentConfirmed() ? "NEW PAID ORDER" : "NEW ORDER";
        String subject = String.format("[%s] %s · %s · Print & Courier Queue",
                subjectPrefix, order.orderNumber(), formatInr(order.totalAmount()));

        String html = buildAdminProductionHtml(order, items, attachedNotes, oversizedNotes);
        return sendEmail(orderNotificationEmails, subject, html, attachments);
    }

    private String buildAdminProductionHtml(
            OrderProductionSnapshot order,
            List<ProductionEmailItem> items,
            Map<Long, List<String>> attachedNotes,
            Map<Long, List<String>> oversizedNotes
    ) {
        String createdIst = (order.createdAt() != null ? order.createdAt() : OffsetDateTime.now())
                .atZoneSameInstant(IST).format(IST_FMT);

        StringBuilder itemsHtml = new StringBuilder();
        int idx = 1;
        for (ProductionEmailItem pItem : items) {
            OrderItemSnapshot it = pItem.item();
            String statusColor = switch (pItem.dtfStatus() != null ? pItem.dtfStatus() : "") {
                case "READY" -> "#10b981";
                case "FAILED" -> "#f43f5e";
                default -> "#f59e0b";
            };
            String statusLabel = switch (pItem.dtfStatus() != null ? pItem.dtfStatus() : "") {
                case "READY" -> "300 DPI DTF READY";
                case "FAILED" -> "DTF RENDER FAILED (USE ORIGINAL)";
                default -> "ORIGINAL ARTWORK";
            };

            List<String> attached = attachedNotes.getOrDefault(it.itemId(), List.of());
            List<String> oversized = oversizedNotes.getOrDefault(it.itemId(), List.of());

            StringBuilder attachInfo = new StringBuilder();
            if (!attached.isEmpty()) {
                attachInfo.append("<p style=\"margin:10px 0 0;font-size:12px;color:#34d399;\">Lossless attachments included: ")
                        .append(escapeHtml(String.join(", ", attached)))
                        .append("</p>");
            }
            for (String note : oversized) {
                attachInfo.append("<p style=\"margin:6px 0 0;font-size:12px;color:#fbbf24;\">")
                        .append(escapeHtml(note))
                        .append("</p>");
            }
            if (pItem.errorMessage() != null && !pItem.errorMessage().isBlank()) {
                attachInfo.append("<p style=\"margin:6px 0 0;font-size:12px;color:#fb7185;\">DTF Note: ")
                        .append(escapeHtml(pItem.errorMessage()))
                        .append("</p>");
            }

            String specsRows = "";
            specsRows += specRow("Garment", firstNonBlank(it.productName(), it.garmentType(), "Custom Apparel"));
            if (hasText(it.color())) specsRows += specRow("Color", it.color());
            if (hasText(it.size())) specsRows += specRow("Size", it.size());
            specsRows += specRow("Quantity", String.valueOf(it.quantity()));
            specsRows += specRow("Unit Price", formatInr(it.unitPrice()));
            if (hasText(pItem.originalFilename())) specsRows += specRow("Original File", pItem.originalFilename());
            if (hasText(pItem.printPlacement())) specsRows += specRow("Placement", pItem.printPlacement());
            if (hasText(pItem.sheetPreset())) specsRows += specRow("Sheet Preset", pItem.sheetPreset());
            if (pItem.printWidthInches() != null) specsRows += specRow("Print Width", pItem.printWidthInches() + " in @ 300 DPI");
            if (pItem.collarDistanceInches() != null) specsRows += specRow("Collar Offset", pItem.collarDistanceInches() + " in below seam");
            if (hasText(pItem.stripColorHex())) specsRows += specRow("BG Strip Color", pItem.stripColorHex() + (pItem.stripSensitivity() != null ? " (sens: " + pItem.stripSensitivity() + ")" : ""));
            if (pItem.halftoneDensity() != null) specsRows += specRow("Halftone Density", pItem.halftoneDensity() + "%");

            StringBuilder imageCards = new StringBuilder();
            if (isHttpUrl(pItem.originalAssetUrl()) || isHttpUrl(pItem.dtfDownloadUrl())) {
                imageCards.append("<table role=\"presentation\" style=\"width:100%;border-collapse:separate;border-spacing:8px 0;margin:14px -8px 0;\"><tr>");
                if (isHttpUrl(pItem.originalAssetUrl())) {
                    String origUrlEsc = escapeHtml(pItem.originalAssetUrl());
                    imageCards.append("""
                            <td style="width:50%%;vertical-align:top;background:#09090b;border:1px solid #27272a;border-radius:10px;padding:12px;">
                              <p style="margin:0 0 8px;font-size:10px;font-weight:700;letter-spacing:1.2px;text-transform:uppercase;color:#a1a1aa;">Actual / Original Image</p>
                              <a href="%s" style="display:block;text-align:center;background:#18181b;border-radius:8px;padding:8px;margin-bottom:10px;">
                                <img src="%s" alt="Original Artwork" style="max-width:100%%;max-height:180px;height:auto;border-radius:4px;display:inline-block;"/>
                              </a>
                              <a href="%s" style="display:block;text-align:center;background:#27272a;color:#f4f4f5;text-decoration:none;font-weight:700;font-size:12px;padding:9px 12px;border-radius:7px;border:1px solid #3f3f46;">Open / Download Original</a>
                              <p style="margin:8px 0 0;font-size:10px;color:#71717a;word-break:break-all;line-height:1.4;"><a href="%s" style="color:#a1a1aa;">%s</a></p>
                            </td>
                            """.formatted(origUrlEsc, origUrlEsc, origUrlEsc, origUrlEsc, origUrlEsc));
                }
                if (isHttpUrl(pItem.dtfDownloadUrl())) {
                    String dtfUrlEsc = escapeHtml(pItem.dtfDownloadUrl());
                    imageCards.append("""
                            <td style="width:50%%;vertical-align:top;background:#09090b;border:1px solid #27272a;border-radius:10px;padding:12px;">
                              <p style="margin:0 0 8px;font-size:10px;font-weight:700;letter-spacing:1.2px;text-transform:uppercase;color:#34d399;">Processed 300 DPI Print Image</p>
                              <a href="%s" style="display:block;text-align:center;background:#18181b;border-radius:8px;padding:8px;margin-bottom:10px;">
                                <img src="%s" alt="Processed 300 DPI DTF PNG" style="max-width:100%%;max-height:180px;height:auto;border-radius:4px;display:inline-block;"/>
                              </a>
                              <a href="%s" style="display:block;text-align:center;background:#ffffff;color:#09090b;text-decoration:none;font-weight:700;font-size:12px;padding:9px 12px;border-radius:7px;">Open / Download 300 DPI PNG</a>
                              <p style="margin:8px 0 0;font-size:10px;color:#71717a;word-break:break-all;line-height:1.4;"><a href="%s" style="color:#6ee7b7;">%s</a></p>
                            </td>
                            """.formatted(dtfUrlEsc, dtfUrlEsc, dtfUrlEsc, dtfUrlEsc, dtfUrlEsc));
                }
                imageCards.append("</tr></table>");
            }

            itemsHtml.append("""
                    <div style="margin-top:16px;background:#18181b;border:1px solid #27272a;border-radius:10px;padding:16px;">
                      <div style="display:flex;justify-content:space-between;align-items:center;margin-bottom:10px;">
                        <strong style="font-size:14px;color:#ffffff;">Item #%d · %s (x%d)</strong>
                        <span style="display:inline-block;font-size:10px;font-weight:700;letter-spacing:0.5px;color:%s;border:1px solid %s;padding:3px 8px;border-radius:999px;margin-left:8px;">%s</span>
                      </div>
                      <table style="width:100%%;border-collapse:collapse;font-size:12px;">
                        %s
                      </table>
                      %s
                      %s
                    </div>
                    """.formatted(
                    idx++,
                    escapeHtml(firstNonBlank(it.productName(), it.garmentType(), "Custom Apparel")),
                    it.quantity(),
                    statusColor, statusColor, escapeHtml(statusLabel),
                    specsRows,
                    imageCards,
                    attachInfo
            ));
        }

        String paymentBadge = order.isPaymentConfirmed()
                ? "<span style=\"background:#064e3b;color:#34d399;border:1px solid #059669;font-size:11px;font-weight:700;padding:4px 10px;border-radius:999px;\">PAYMENT CONFIRMED</span>"
                : "<span style=\"background:#451a03;color:#fbbf24;border:1px solid #d97706;font-size:11px;font-weight:700;padding:4px 10px;border-radius:999px;\">PENDING / MANUAL</span>";

        return """
                <div style="font-family:Arial,Helvetica,sans-serif;background:#0b0b0c;color:#f4f4f5;padding:24px;">
                  <div style="max-width:680px;margin:0 auto;background:#111114;border:1px solid #27272a;border-radius:14px;padding:24px;">
                    <div style="border-bottom:1px solid #27272a;padding-bottom:16px;">
                      <p style="margin:0;font-size:11px;letter-spacing:3px;text-transform:uppercase;color:#a1a1aa;">SHADE // 01 · Tirupur Production Dispatch</p>
                      <h1 style="margin:8px 0 6px;font-size:24px;color:#ffffff;font-family:monospace;">%s</h1>
                      <div style="margin-top:6px;">%s &nbsp; <strong style="color:#ffffff;font-size:15px;">%s</strong> &nbsp; <span style="font-size:12px;color:#a1a1aa;">%s</span></div>
                      <p style="margin:8px 0 0;font-size:11px;color:#71717a;font-family:monospace;">
                        Razorpay Order: %s &nbsp;|&nbsp; Payment ID: %s
                      </p>
                    </div>

                    <div style="margin-top:20px;background:#18181b;border:1px solid #27272a;border-radius:10px;padding:16px;">
                      <p style="margin:0 0 8px;font-size:11px;letter-spacing:1.5px;text-transform:uppercase;color:#a1a1aa;font-weight:700;">Courier Packing / Shipping Label</p>
                      <p style="margin:0;font-size:15px;font-weight:700;color:#ffffff;">%s</p>
                      <p style="margin:4px 0 0;font-size:13px;color:#d4d4d8;line-height:1.5;">
                        %s<br/>
                        %s — %s
                      </p>
                      <p style="margin:6px 0 0;font-size:13px;color:#a1a1aa;font-family:monospace;">Phone: %s</p>
                    </div>

                    <div style="margin-top:20px;">
                      <p style="margin:0;font-size:11px;letter-spacing:1.5px;text-transform:uppercase;color:#a1a1aa;font-weight:700;">Print Job Items (%d)</p>
                      %s
                    </div>

                    <hr style="border:none;border-top:1px solid #27272a;margin:24px 0 12px;"/>
                    <p style="margin:0;font-size:11px;color:#71717a;line-height:1.5;">
                      Note: Both links point directly to full-resolution, uncompressed files in Cloudflare R2 (presigned links stay active for 7 days).
                    </p>
                  </div>
                </div>
                """.formatted(
                escapeHtml(order.orderNumber()),
                paymentBadge,
                escapeHtml(formatInr(order.totalAmount())),
                escapeHtml(createdIst),
                escapeHtml(firstNonBlank(order.razorpayOrderId(), "—")),
                escapeHtml(firstNonBlank(order.razorpayPaymentId(), "—")),
                escapeHtml(firstNonBlank(order.shippingName(), "Customer")),
                escapeHtml(firstNonBlank(order.shippingAddressLine(), "—")),
                escapeHtml(firstNonBlank(order.city(), "—")),
                escapeHtml(firstNonBlank(order.postalCode(), "—")),
                escapeHtml(firstNonBlank(order.shippingPhone(), "—")),
                items.size(),
                itemsHtml
        );
    }

    private String specRow(String label, String value) {
        return String.format(
                "<tr><td style=\"padding:3px 0;color:#a1a1aa;width:140px;vertical-align:top;\">%s</td><td style=\"padding:3px 0;color:#f4f4f5;font-weight:600;\">%s</td></tr>",
                escapeHtml(label),
                escapeHtml(value)
        );
    }

    private String formatInr(BigDecimal amount) {
        BigDecimal safe = amount != null ? amount : BigDecimal.ZERO;
        NumberFormat nf = NumberFormat.getCurrencyInstance(new Locale("en", "IN"));
        nf.setMaximumFractionDigits(0);
        return nf.format(safe);
    }

    private String formatMb(long bytes) {
        if (bytes < 1024 * 1024) {
            return String.format("%.1f KB", bytes / 1024.0);
        }
        return String.format("%.2f MB", bytes / (1024.0 * 1024.0));
    }

    private String sanitizeFilename(String name) {
        if (name == null || name.isBlank()) return "artwork.png";
        return name.replaceAll("[^a-zA-Z0-9._-]", "_");
    }

    private boolean isHttpUrl(String s) {
        return s != null && (s.startsWith("http://") || s.startsWith("https://"));
    }

    private boolean hasText(String s) {
        return s != null && !s.isBlank();
    }

    private String firstNonBlank(String... values) {
        for (String v : values) {
            if (v != null && !v.isBlank()) return v;
        }
        return null;
    }

    private String escapeHtml(String input) {
        if (input == null) return "";
        return input
                .replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;")
                .replace("'", "&#39;");
    }

    private Map<String, String> readDotEnvFile() {
        Map<String, String> map = new HashMap<>();
        try {
            Path[] candidates = {
                    Path.of(".env"),
                    Path.of("..", ".env"),
                    Path.of("mc_be", ".env"),
                    Path.of("d:", "Tshirt_Business", "WebAPP", "Github", "mc_be", ".env")
            };
            for (Path p : candidates) {
                if (Files.exists(p)) {
                    for (String line : Files.readAllLines(p)) {
                        line = line.trim();
                        if (line.isEmpty() || line.startsWith("#")) continue;
                        int eq = line.indexOf('=');
                        if (eq > 0) {
                            map.put(line.substring(0, eq).trim(), line.substring(eq + 1).trim());
                        }
                    }
                    break;
                }
            }
        } catch (Exception ignored) {}
        return map;
    }
}
