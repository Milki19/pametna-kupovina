package rs.pametnakupovina.backend.account;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.HandlerInterceptor;

import java.time.Duration;

/**
 * Izveštaj o padu i merenje iz pregledača upisuju se bez naloga, pa ih limit
 * po nalogu ne broji. Jedan telefon pošalje par izveštaja pri pokretanju;
 * skripta koja šalje stotine u minuti puni samo disk (pregled bezbednosti
 * 10.12.2026).
 */
@Component
public class PublicWriteRateLimitInterceptor implements HandlerInterceptor {

    static final int WRITES_PER_MINUTE = 60;

    private final RequestCounter counter;

    public PublicWriteRateLimitInterceptor(RequestCounter counter) {
        this.counter = counter;
    }

    @Override
    public boolean preHandle(
            HttpServletRequest request,
            HttpServletResponse response,
            Object handler
    ) {
        if (!"POST".equals(request.getMethod())) {
            return true;
        }

        if (counter.countAndGet("public-write:" + request.getRemoteAddr(), Duration.ofMinutes(1))
                > WRITES_PER_MINUTE) {
            throw new ResponseStatusException(
                    HttpStatus.TOO_MANY_REQUESTS,
                    "Previše zahteva sa ove mreže. Sačekaj minut pa probaj ponovo."
            );
        }

        return true;
    }
}
