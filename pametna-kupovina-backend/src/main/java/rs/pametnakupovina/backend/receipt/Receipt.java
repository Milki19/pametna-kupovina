package rs.pametnakupovina.backend.receipt;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

/**
 * @param currency  ISO 4217 code the receipt was paid in
 * @param itemsRead false dok stavke nisu pročitane sa stranice Poreske
 *                  uprave; račun je i tada pun račun — zna se gde, kada i
 *                  koliko
 */
public record Receipt(
        long id,
        String invoiceNumber,
        String shopName,
        Instant issuedAt,
        BigDecimal totalAmount,
        String currency,
        boolean itemsRead,
        List<ReceiptItem> items
) {

    /**
     * @param productFamilyId proizvod iz kataloga kad se naziv sa kase sigurno
     *                        poklopi sa njim; prazno je i uobičajeno i u redu
     * @param productName     naziv tog proizvoda u katalogu, za „Na spisak"
     *                        sa računa: spisak piše kao katalog, ne kao kasa
     */
    public record ReceiptItem(
            int lineNumber,
            String name,
            BigDecimal quantity,
            String unitOfMeasure,
            BigDecimal unitPrice,
            BigDecimal totalPrice,
            Long productFamilyId,
            String productName
    ) {

        public ReceiptItem(
                int lineNumber,
                String name,
                BigDecimal quantity,
                String unitOfMeasure,
                BigDecimal unitPrice,
                BigDecimal totalPrice,
                Long productFamilyId
        ) {
            this(lineNumber, name, quantity, unitOfMeasure, unitPrice, totalPrice, productFamilyId, null);
        }

        public ReceiptItem withProductFamily(Long productFamilyId) {
            return new ReceiptItem(
                    lineNumber, name, quantity, unitOfMeasure,
                    unitPrice, totalPrice, productFamilyId, null
            );
        }
    }
}
