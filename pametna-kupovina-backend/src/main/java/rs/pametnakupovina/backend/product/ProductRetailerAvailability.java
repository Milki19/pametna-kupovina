package rs.pametnakupovina.backend.product;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * @param saleRegularPrice what the chain's lowest price costs when it is not
 *                         on sale; null when that price is not a sale today
 * @param discountPercent  how much the sale takes off, in whole percent;
 *                         null without a sale
 * @param saleEndDate      the last day of the sale, when the chain says
 * @param nearestStoreMeters metres to the chain's nearest shop within 20 km
 *                         of the place searched from; null when the place
 *                         is not sent or the chain has no shop that near
 * @param nearby           whether the chain has a shop within 20 km; null
 *                         when the search sent no place. Clients list the
 *                         chains nearby first: a cheaper price in Kula or
 *                         Nova Pazova is no use in Belgrade (test 11.12.2026)
 */
public record ProductRetailerAvailability(
        String retailerCode,
        String retailerName,
        LocalDate latestPriceDate,
        int storeCount,
        int formatCount,
        BigDecimal minimumEffectivePrice,
        // Every offer of the chain is below half of the product's typical
        // price across chains (V72); the minimum shown is one of them.
        boolean priceNeedsCheck,
        BigDecimal saleRegularPrice,
        Integer discountPercent,
        LocalDate saleEndDate,
        Double nearestStoreMeters,
        Boolean nearby
) {

    public ProductRetailerAvailability(
            String retailerCode,
            String retailerName,
            LocalDate latestPriceDate,
            int storeCount,
            int formatCount,
            BigDecimal minimumEffectivePrice,
            boolean priceNeedsCheck,
            BigDecimal saleRegularPrice,
            LocalDate saleEndDate
    ) {
        this(
                retailerCode,
                retailerName,
                latestPriceDate,
                storeCount,
                formatCount,
                minimumEffectivePrice,
                priceNeedsCheck,
                Discounts.percent(saleRegularPrice, minimumEffectivePrice) == null
                        ? null : saleRegularPrice,
                Discounts.percent(saleRegularPrice, minimumEffectivePrice),
                Discounts.percent(saleRegularPrice, minimumEffectivePrice) == null
                        ? null : saleEndDate,
                null,
                null
        );
    }

    /** The same chain, with how far its nearest shop is from the place searched from. */
    public ProductRetailerAvailability near(Double meters) {
        return new ProductRetailerAvailability(retailerCode, retailerName, latestPriceDate, storeCount,
                formatCount, minimumEffectivePrice, priceNeedsCheck, saleRegularPrice, discountPercent,
                saleEndDate, meters, meters != null);
    }
}
