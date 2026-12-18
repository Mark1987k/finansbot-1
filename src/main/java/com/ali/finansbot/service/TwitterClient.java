package com.ali.finansbot.service;

import com.microsoft.playwright.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Twitter (X) API kullanmadan, Playwright browser otomasyonu ile tweet atar.
 *
 * Çalışma mantığı:
 * 1. Daha önce kaydedilmiş auth.json (session/cookie) dosyasını yükler
 * 2. Chromium tarayıcısını başlatır
 * 3. x.com'a gider, tweet yazar, "Post" butonuna basar
 * 4. Session'ı günceller (cookie yenileme)
 *
 * İlk kurulumda SessionGenerator ile auth.json oluşturulmalıdır.
 */
@Service
public class TwitterClient {

    private final String sessionPath;
    private final boolean headless;

    /** Tweet gönderimi arasındaki retry sayısı */
    private static final int MAX_RETRIES = 2;

    private static final String DIALOG_COMPOSE_SELECTOR = String.join(", ",
            "[role='dialog'] [data-testid^='tweetTextarea']",
            "[role='dialog'] div[role='textbox'][contenteditable='true']",
            "[role='dialog'] [contenteditable='true']",
            "[role='dialog'] textarea"
    );
    private static final String PAGE_COMPOSE_SELECTOR = String.join(", ",
            "[data-testid='primaryColumn'] div[data-testid^='tweetTextarea']",
            "[data-testid='primaryColumn'] div[role='textbox'][contenteditable='true']",
            "[data-testid='primaryColumn'] [contenteditable='true']",
            "[data-testid='primaryColumn'] textarea",
            "div[data-testid^='tweetTextarea']",
            "div[role='textbox'][contenteditable='true']"
    );
    private static final String ANY_COMPOSE_SELECTOR = DIALOG_COMPOSE_SELECTOR + ", " + PAGE_COMPOSE_SELECTOR;
    private static final String DIALOG_POST_BUTTON_SELECTOR = String.join(", ",
            "[role='dialog'] button[data-testid='tweetButton']",
            "[role='dialog'] button[data-testid='tweetButtonInline']",
            "[role='dialog'] button:has-text('Gönderi')",
            "[role='dialog'] button:has-text('Post')"
    );
    private static final String PAGE_POST_BUTTON_SELECTOR = String.join(", ",
            "[data-testid='primaryColumn'] button[data-testid='tweetButtonInline']",
            "[data-testid='primaryColumn'] button[data-testid='tweetButton']",
            "[data-testid='primaryColumn'] button:has-text('Gönderi')",
            "[data-testid='primaryColumn'] button:has-text('Post')",
            "button[data-testid='tweetButton']",
            "button[data-testid='tweetButtonInline']"
    );
    private static final Path SCREENSHOT_DIR = Paths.get("debug-screenshots");
    private static final DateTimeFormatter TS_FORMAT = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");

    private static class SessionException extends RuntimeException {
        SessionException(String message) {
            super(message);
        }
    }

    public TwitterClient(
            @Value("${twitter.session-path:auth.json}") String sessionPath,
            @Value("${twitter.headless:true}") boolean headless) {
        this.sessionPath = sessionPath;
        this.headless = headless;
    }

    /**
     * Playwright ile X.com'a tweet gönderir.
     *
     * @param text tweet içeriği (max 280 karakter)
     */
    public void postTweet(String text) {
        Path session = Paths.get(sessionPath);

        if (!Files.exists(session)) {
            System.out.println("[Twitter] ❌ auth.json bulunamadı! Önce SessionGenerator çalıştırın.");
            System.out.println("[Twitter] Komut: mvn exec:java -Dexec.mainClass=com.ali.finansbot.util.SessionGenerator");
            return;
        }

        for (int attempt = 1; attempt <= MAX_RETRIES; attempt++) {
            try {
                doPostTweet(text, session);
                return; // Başarılı
            } catch (SessionException e) {
                System.out.printf("[Twitter] ❌ Oturum hatası (tekrar denenmiyor): %s%n", e.getMessage());
                return;
            } catch (Exception e) {
                System.out.printf("[Twitter] ❌ Tweet gönderilemedi (deneme %d/%d): %s%n",
                        attempt, MAX_RETRIES, e.getMessage());
                if (attempt < MAX_RETRIES) {
                    sleep(5000); // Retry öncesi bekle
                }
            }
        }
        System.out.println("[Twitter] ❌ Tüm denemeler başarısız oldu.");
    }

    private void doPostTweet(String text, Path session) {
        try (Playwright pw = Playwright.create()) {
            Browser browser = pw.chromium().launch(
                    new BrowserType.LaunchOptions()
                            .setHeadless(headless)
                            .setArgs(List.of(
                                    "--disable-blink-features=AutomationControlled",
                                    "--no-sandbox",
                                    "--disable-dev-shm-usage"
                            ))
            );

            BrowserContext context = browser.newContext(
                    new Browser.NewContextOptions()
                            .setStorageStatePath(session)
                            .setViewportSize(1280, 800)
                            .setUserAgent("Mozilla/5.0 (Windows NT 10.0; Win64; x64) " +
                                    "AppleWebKit/537.36 (KHTML, like Gecko) " +
                                    "Chrome/131.0.0.0 Safari/537.36")
                            .setLocale("tr-TR")
                            .setTimezoneId("Europe/Istanbul")
            );

            Page page = context.newPage();

            // Navigator.webdriver özelliğini gizle (bot algılama önlemi)
            page.addInitScript("Object.defineProperty(navigator, 'webdriver', {get: () => undefined})");

            try {
                // --- 1) Ana sayfaya git ---
                System.out.println("[Twitter] 🌐 x.com'a gidiliyor...");
                page.navigate("https://x.com/home", new Page.NavigateOptions()
                        .setTimeout(60000));
                
                // NETWORKIDLE KALDIRILDI - Twitter arka planda sürekli veri çektiği için timeout'a düşürüyordu.
                humanDelay(3000, 5000);

                // --- 2) Cloudflare/interstitial beklemesi ve oturum kontrolü ---
                waitForCloudflareIfPresent(page, 20000);
                checkSessionState(page, "home");

                // Cookie consent banner varsa kapat
                dismissCookieBanner(page);

                // --- 3) Tweet compose alanına yaz ---
                System.out.println("[Twitter] ✏️ Tweet yazılıyor...");

                boolean inDialog = false;
                Locator composeBox = firstVisible(page, DIALOG_COMPOSE_SELECTOR);
                if (composeBox != null) {
                    inDialog = true;
                } else {
                    composeBox = firstVisible(page, PAGE_COMPOSE_SELECTOR);
                }

                // Eğer /home üzerinde compose kutusu görünmüyorsa /compose/post sayfasına git
                if (composeBox == null) {
                    page.navigate("https://x.com/compose/post", new Page.NavigateOptions().setTimeout(60000));
                    humanDelay(2000, 4000);
                    waitForCloudflareIfPresent(page, 20000);
                    checkSessionState(page, "compose");
                    dismissCookieBanner(page);

                    page.locator(ANY_COMPOSE_SELECTOR).first()
                            .waitFor(new Locator.WaitForOptions().setTimeout(20000));

                    composeBox = firstVisible(page, DIALOG_COMPOSE_SELECTOR);
                    if (composeBox != null) {
                        inDialog = true;
                    } else {
                        composeBox = page.locator(ANY_COMPOSE_SELECTOR).first();
                    }
                }

                System.out.println("[Twitter] 🎯 Compose kutusu bulundu (dialog=" + inDialog + "): "
                        + describeElement(composeBox));

                composeBox.click();
                humanDelay(500, 1000);

                // Karakter karakter yazma — daha doğal görünür
                typeHumanLike(page, composeBox, text);

                humanDelay(1000, 2000);

                // --- 4) Post butonuna bas ---
                System.out.println("[Twitter] 📤 Tweet gönderiliyor...");
                try {
                    String btnSelector = inDialog ? DIALOG_POST_BUTTON_SELECTOR : PAGE_POST_BUTTON_SELECTOR;
                    Locator postButton = firstVisible(page, btnSelector);
                    if (postButton == null) {
                        postButton = page.locator(DIALOG_POST_BUTTON_SELECTOR + ", " + PAGE_POST_BUTTON_SELECTOR).first();
                        postButton.waitFor(new Locator.WaitForOptions().setTimeout(10000));
                    }
                    System.out.println("[Twitter] 🎯 Gönder butonu bulundu: " + describeElement(postButton));
                    postButton.click();
                } catch (Exception e) {
                    System.out.println("[Twitter] ⚠️ Post butonu bulunamadı, Ctrl+Enter ile gönderim deneniyor...");
                    // Kutuya odaklan ve klavye kısayoluyla gönder (Kurşun geçirmez yöntem)
                    composeBox.focus();
                    composeBox.press("Control+Enter");
                }

                // Tweet'in gönderildiğini bekle
                humanDelay(3000, 5000);

                // --- 5) Başarı kontrolü ---
                // Post sonrası hata mesajı var mı kontrol et
                Locator errorToast = page.locator("[data-testid='toast']").first();
                if (errorToast.isVisible()) {
                    String toastText = errorToast.textContent();
                    System.out.println("[Twitter] 🔔 Toast mesajı: " + toastText);
                    if (toastText != null && toastText.toLowerCase(Locale.ROOT).contains("error")) {
                        throw new RuntimeException("Tweet hatası: " + toastText);
                    }
                }

                // Dialog hâlâ açıksa gönderim tamamlanmamış olabilir
                if (inDialog && page.locator(DIALOG_COMPOSE_SELECTOR).first().isVisible()) {
                    throw new RuntimeException("Gönder sonrası compose penceresi hâlâ açık kaldı");
                }

                // --- 6) Session güncelle ---
                context.storageState(new BrowserContext.StorageStateOptions()
                        .setPath(session));
                System.out.println("[Twitter] 💾 Session güncellendi.");

                System.out.println("[Twitter] ✅ Tweet başarıyla gönderildi! (Playwright)");

            } catch (Exception e) {
                saveFailureDiagnostics(page);
                throw e;
            } finally {
                browser.close();
            }
        }
    }

    private void checkSessionState(Page page, String stage) {
        String currentUrl = safeUrl(page);
        String title = safeTitle(page);
        System.out.printf("[Twitter] 🔎 Sayfa (%s): url=%s | title=%s%n", stage, currentUrl, title);

        String lowerUrl = currentUrl.toLowerCase(Locale.ROOT);
        if (isAccountChallengeUrl(lowerUrl)) {
            System.out.println("[Twitter] ❌ HESAP DOĞRULAMA / KİLİT / ONAY SAYFASI algılandı.");
            throw new SessionException("Hesap doğrulama veya kilit sayfasına yönlendirildi: " + currentUrl);
        }

        if (isLoginOrLoggedOutUrl(currentUrl, lowerUrl)) {
            System.out.println("[Twitter] ❌ SESSION EXPIRED! auth.json süresi dolmuş veya geçersiz.");
            System.out.println("[Twitter] ⚠️ SessionGenerator'ı tekrar çalıştırıp yeni auth.json oluşturun ve TWITTER_SESSION_B64 secret'ını güncelleyin.");
            System.out.println("[Twitter] Komut: mvn exec:java -Dexec.mainClass=com.ali.finansbot.util.SessionGenerator");
            throw new SessionException("Session expired — yeniden giriş gerekiyor (" + currentUrl + ")");
        }
    }

    private boolean isAccountChallengeUrl(String lowerUrl) {
        return lowerUrl.contains("/account/access")
                || lowerUrl.contains("/i/flow/consent_flow")
                || lowerUrl.contains("/account/login_verification");
    }

    private boolean isLoginOrLoggedOutUrl(String url, String lowerUrl) {
        if (lowerUrl.contains("/login")
                || lowerUrl.contains("/i/flow/login")
                || lowerUrl.contains("/i/jf/onboarding")
                || lowerUrl.contains("mode=login")
                || lowerUrl.contains("redirect_after_login")) {
            return true;
        }
        try {
            URI uri = URI.create(url);
            String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.ROOT);
            String path = uri.getPath() == null ? "" : uri.getPath();
            boolean isXHost = host.equals("x.com") || host.equals("www.x.com")
                    || host.equals("twitter.com") || host.equals("www.twitter.com");
            if (isXHost && (path.isEmpty() || path.equals("/"))) {
                return true;
            }
        } catch (IllegalArgumentException ignored) {
            // Geçersiz URL ise yukarıdaki substring kontrolleri yeterlidir
        }
        return false;
    }

    private void waitForCloudflareIfPresent(Page page, long maxWaitMs) {
        long deadline = System.currentTimeMillis() + maxWaitMs;
        while (System.currentTimeMillis() < deadline) {
            String title = safeTitle(page).toLowerCase(Locale.ROOT);
            if (!title.contains("bir dakika") && !title.contains("just a moment")) {
                return;
            }
            System.out.println("[Twitter] ⏳ Cloudflare kontrol ekranı bekleniyor... title=" + safeTitle(page));
            sleep(2000);
        }
    }

    private Locator firstVisible(Page page, String selector) {
        try {
            Locator loc = page.locator(selector).locator("visible=true").first();
            if (loc.count() > 0) {
                return loc;
            }
        } catch (Exception ignored) {
            // Seçici eşleşmezse null dön
        }
        return null;
    }

    private String describeElement(Locator locator) {
        try {
            Object info = locator.evaluate("""
                    el => ({
                        tag: el.tagName,
                        role: el.getAttribute('role'),
                        testid: el.getAttribute('data-testid'),
                        contenteditable: el.getAttribute('contenteditable'),
                        ariaLabel: el.getAttribute('aria-label'),
                        text: (el.innerText || '').trim().slice(0, 40),
                        disabled: !!el.disabled || el.getAttribute('aria-disabled') === 'true'
                    })
                    """);
            return String.valueOf(info);
        } catch (Exception e) {
            return "<describe failed: " + e.getMessage() + ">";
        }
    }

    private void saveFailureDiagnostics(Page page) {
        System.out.printf("[Twitter] 🔎 Hata anı URL: %s | Title: %s%n", safeUrl(page), safeTitle(page));
        try {
            Object domSummary = page.evaluate("""
                    () => {
                        const pick = (sel) => Array.from(document.querySelectorAll(sel)).slice(0, 12).map(el => ({
                            tag: el.tagName,
                            role: el.getAttribute('role'),
                            testid: el.getAttribute('data-testid'),
                            ce: el.getAttribute('contenteditable'),
                            aria: el.getAttribute('aria-label'),
                            placeholder: el.getAttribute('placeholder'),
                            text: (el.innerText || '').trim().slice(0, 30),
                            vis: !!(el.offsetWidth || el.offsetHeight || el.getClientRects().length)
                        }));
                        return {
                            dialogs: document.querySelectorAll('[role="dialog"]').length,
                            textboxes: pick('[role="textbox"], [contenteditable="true"], textarea'),
                            tweetTestIds: pick('[data-testid*="tweet" i], [data-testid*="post" i], [data-testid*="compose" i]'),
                            dialogButtons: pick('[role="dialog"] button')
                        };
                    }
                    """);
            System.out.println("[Twitter] 🧩 DOM özeti: " + domSummary);
        } catch (Exception domErr) {
            System.out.println("[Twitter] ⚠️ DOM özeti alınamadı: " + domErr.getMessage());
        }
        try {
            Files.createDirectories(SCREENSHOT_DIR);
            Path screenshotPath = SCREENSHOT_DIR.resolve("twitter-error-" + LocalDateTime.now().format(TS_FORMAT) + ".png");
            page.screenshot(new Page.ScreenshotOptions().setPath(screenshotPath).setFullPage(false));
            System.out.println("[Twitter] 📸 Hata ekran görüntüsü kaydedildi: " + screenshotPath.toAbsolutePath());
        } catch (Exception screenshotErr) {
            System.out.println("[Twitter] ⚠️ Ekran görüntüsü alınamadı: " + screenshotErr.getMessage());
        }
    }

    private String safeUrl(Page page) {
        try {
            return page.url();
        } catch (Exception e) {
            return "<unknown>";
        }
    }

    private String safeTitle(Page page) {
        try {
            return page.title();
        } catch (Exception e) {
            return "<unknown>";
        }
    }

    /**
     * İnsan benzeri yazma — karakter karakter, rastgele gecikmelerle
     */
    private void typeHumanLike(Page page, Locator target, String text) {
        // Emojilerin (Surrogate Pairs) bozulmaması için charArray yerine codePoints kullanıyoruz
        text.codePoints().forEach(cp -> {
            String character = new String(Character.toChars(cp));
            target.pressSequentially(character,
                    new Locator.PressSequentiallyOptions()
                            .setDelay(ThreadLocalRandom.current().nextInt(20, 80)));
        });
    }

    /**
     * Cookie consent banner'ını kapatır (varsa)
     */
    private void dismissCookieBanner(Page page) {
        try {
            // X.com bazen cookie consent gösteriyor
            Locator cookieBtn = page.locator(
                    "div[role='button']:has-text('Refuse non-essential cookies'), " +
                    "button:has-text('Refuse non-essential cookies'), " +
                    "div[role='button']:has-text('Gerekli olmayan çerezleri reddet'), " +
                    "button:has-text('Gerekli olmayan çerezleri reddet')"
            ).first();
            if (cookieBtn.isVisible()) {
                cookieBtn.click();
                humanDelay(1000, 2000);
                System.out.println("[Twitter] 🍪 Cookie banner kapatıldı.");
            }
        } catch (Exception ignored) {
            // Banner yoksa sorun değil
        }
    }

    /**
     * İnsan benzeri rastgele bekleme
     */
    private void humanDelay(int minMs, int maxMs) {
        sleep(ThreadLocalRandom.current().nextInt(minMs, maxMs));
    }

    private void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
