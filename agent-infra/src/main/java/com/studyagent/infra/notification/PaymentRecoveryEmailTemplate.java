package com.studyagent.infra.notification;

/** Render both alternatives before the durable email action is dispatched. */
final class PaymentRecoveryEmailTemplate {
    private static final String SUBJECT = "Action needed: complete your Verla subscription payment";
    private static final String TITLE = "Your subscription payment couldn’t be completed";
    private static final String INTRO = "Please review your payment details to restore access to your membership benefits.";
    private static final String OPTIONS = "You can update your payment method, complete any verification requested by your bank, or pay the original invoice.";
    private static final String PAUSED = "While payment is pending, paid features and credits—including add-on credits—are paused. Your existing work remains available to view.";
    private static final String RESTORED = "Once payment is completed, your subscription will restart with a full billing period and full plan credits from the payment date.";
    private static final String DEADLINE_NOTE = "If you turn off auto-renewal, the subscription may end sooner. Check the payment page for the current deadline.";
    private static final String SIGNOFF = "The Verla team";

    record Content(String subject, String text, String html) {}

    private PaymentRecoveryEmailTemplate() {}

    static Content render(String amount, String deadline, String url) {
        String text = String.join("\n\n", TITLE, INTRO,
                "Amount due: " + amount + "\nOriginal payment deadline: " + deadline, DEADLINE_NOTE,
                "Review payment\n" + url, OPTIONS, PAUSED, RESTORED, SIGNOFF);
        // Tables and inline styles also work in email clients without JavaScript, web fonts or remote images.
        String html = """
                <!doctype html>
                <html lang="en">
                <head><meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1"></head>
                <body style="margin:0;padding:0;background-color:#f5f5f4;color:#171717;font-family:Arial,Helvetica,sans-serif;">
                  <div style="display:none;max-height:0;overflow:hidden;">%5$s</div>
                  <table role="presentation" width="100%%" cellpadding="0" cellspacing="0" style="background-color:#f5f5f4;">
                    <tr><td align="center" style="padding:32px 12px;">
                      <table role="presentation" width="600" cellpadding="0" cellspacing="0" style="width:100%%;max-width:600px;background-color:#ffffff;border:1px solid #e7e5e4;border-radius:20px;">
                        <tr><td style="padding:32px 24px 20px;font-size:24px;font-weight:700;letter-spacing:-1px;">Verla</td></tr>
                        <tr><td style="padding:0 24px;">
                          <h1 style="margin:0 0 16px;font-size:28px;line-height:36px;letter-spacing:-0.7px;">%4$s</h1>
                          <p style="margin:0 0 24px;font-size:16px;line-height:26px;color:#525252;">%5$s</p>
                          <table role="presentation" width="100%%" cellpadding="0" cellspacing="0" style="background-color:#f2f8f4;border:1px solid #e3ece6;border-radius:14px;">
                            <tr><td style="padding:20px 20px 4px;font-size:14px;line-height:22px;color:#525252;">Amount due</td></tr>
                            <tr><td style="padding:0 20px 20px;font-size:30px;line-height:38px;font-weight:700;">%1$s</td></tr>
                            <tr><td style="padding:0 20px 4px;font-size:14px;line-height:22px;color:#525252;">Original payment deadline</td></tr>
                            <tr><td style="padding:0 20px 20px;font-size:15px;line-height:24px;">%2$s</td></tr>
                          </table>
                          <p style="margin:0 0 24px;font-size:15px;line-height:25px;color:#525252;">%9$s</p>
                          <table role="presentation" width="100%%" cellpadding="0" cellspacing="0">
                            <tr><td align="center" style="padding:24px 0;">
                              <a href="%3$s" style="display:block;padding:16px 24px;background-color:#171717;border:1px solid #171717;border-radius:12px;color:#ffffff;font-size:16px;line-height:22px;font-weight:600;text-align:center;text-decoration:none;">Review payment</a>
                            </td></tr>
                          </table>
                          <p style="margin:0 0 20px;font-size:15px;line-height:25px;color:#525252;">%6$s</p>
                          <p style="margin:0 0 20px;font-size:15px;line-height:25px;color:#525252;">%7$s</p>
                          <p style="margin:0 0 20px;font-size:15px;line-height:25px;color:#525252;">%8$s</p>
                          <p style="margin:0 0 24px;font-size:15px;line-height:25px;">%10$s</p>
                        </td></tr>
                        <tr><td style="padding:20px 24px 24px;border-top:1px solid #eeeeee;font-size:12px;line-height:20px;color:#737373;">
                          If the button doesn’t work, open this link:<br>
                          <a href="%3$s" style="color:#525252;text-decoration:underline;word-break:break-all;">%3$s</a>
                        </td></tr>
                      </table>
                    </td></tr>
                  </table>
                </body>
                </html>
                """.formatted(escape(amount), escape(deadline), escape(url), escape(TITLE), escape(INTRO),
                        escape(OPTIONS), escape(PAUSED), escape(RESTORED), escape(DEADLINE_NOTE), escape(SIGNOFF));
        return new Content(SUBJECT, text, html);
    }

    private static String escape(String value) {
        return value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;").replace("'", "&#39;");
    }
}
