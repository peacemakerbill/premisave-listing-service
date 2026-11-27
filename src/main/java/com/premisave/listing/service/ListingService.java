package com.premisave.listing.service;

import com.premisave.listing.client.AuthServiceClient;
import com.premisave.listing.dto.ListingRequest;
import com.premisave.listing.dto.ListingUpdateRequest;
import com.premisave.listing.dto.ImageListResponse;
import com.premisave.listing.dto.ListingResponse;
import com.premisave.listing.dto.MyListingResponse;
import com.premisave.listing.dto.auth_service.UserSummaryResponse;
import com.premisave.listing.entity.*;
import com.premisave.listing.enums.ListingCategory;
import com.premisave.listing.enums.ListingStatus;
import com.premisave.listing.enums.PriceUnit;
import com.premisave.listing.exception.AuthenticationFailedException;
import com.premisave.listing.exception.NotFoundException;
import com.premisave.listing.repository.*;
import com.premisave.listing.security.JwtService;
import com.premisave.listing.storage.StoredImage;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.regex.Pattern;

@Slf4j
@Service
@RequiredArgsConstructor
public class ListingService {

    private final ShortTermRentalRepository shortTermRentalRepository;
    private final LongTermRentalRepository longTermRentalRepository;
    private final LandSaleRepository landSaleRepository;
    private final HouseSaleRepository houseSaleRepository;
    private final LeaseRepository leaseRepository;
    private final AuthServiceClient authServiceClient;
    private final ImageStorageService imageStorage;
    private final JwtService jwtService; // for role extraction
    private final MongoTemplate mongoTemplate;
    private final ListingSettingsService settingsService;

    // ====================== CREATE ======================

    /**
     * NOTE: this used to wrap its entire body in try/catch(Exception e),
     * log the exception with a trailing throwable (printing a full stack
     * trace on every failure, including routine ones like "auth-service is
     * down"), and re-wrap EVERY failure into a generic RuntimeException
     * with a "Failed to create listing: " prefix. That discarded the real
     * exception type before it ever reached GlobalExceptionHandler — so an
     * auth failure, a permissions failure, and a genuine bug all looked
     * identical: a 400 with a stack trace. Removed entirely: every
     * exception this method can throw (AuthenticationFailedException,
     * AccessDeniedException, IllegalArgumentException, a Mongo hiccup) now
     * has its own correct, quietly-logged handler in GlobalExceptionHandler
     * — there's nothing left for a local catch to usefully add.
     */
    @Transactional
    public ListingResponse createListing(ListingRequest request, String authorizationHeader) {
        UserSummaryResponse user = authServiceClient.getCurrentUser(authorizationHeader);
        if (user == null || user.getId() == null) {
            throw new AuthenticationFailedException("User authentication failed. Please login again.");
        }

        // ====================== ROLE CHECK ======================
        // Extract the raw token (strip "Bearer " prefix if present)
        String token = authorizationHeader;
        if (token != null && token.startsWith("Bearer ")) {
            token = token.substring(7);
        }
        String role = jwtService.extractRole(token);
        if (!"HOME_OWNER".equals(role)) {
            // This is a permissions failure, not a generic domain error —
            // AccessDeniedException gets a clean 403 from
            // GlobalExceptionHandler instead of a 400.
            throw new AccessDeniedException(
                "Access denied: only HOME_OWNER accounts can create listings. " +
                "Your current role is: " + (role != null ? role : "unknown")
            );
        }
        // ========================================================

        if (request.getImageUrls() == null) {
            request.setImageUrls(new ArrayList<>());
        }

        Listing listing = createSpecificListing(request);

        listing.setOwnerId(user.getId());
        listing.setTitle(request.getTitle());
        listing.setDescription(request.getDescription());
        listing.setCategory(request.getCategory());
        listing.setPrice(request.getPrice() != null ? request.getPrice() : BigDecimal.ZERO);
        listing.setPriceUnit(resolvePriceUnit(request.getPriceUnit(), request.getCategory()));
        if (listing instanceof ShortTermRental st) {
            // Overrides whatever price/priceUnit was just set above — for
            // this category the real prices are pricePerDay/pricePerNight;
            // the base Listing fields are a derived "starting from" value
            // that exists purely so search/sort (which only knows about
            // one price field) still has something sensible to compare.
            applyPrimaryPriceFromShortTermRates(st);
        }
        listing.setLatitude(request.getLatitude());
        listing.setLongitude(request.getLongitude());
        listing.setAddress(request.getAddress());
        listing.setCity(request.getCity());
        listing.setCountry(request.getCountry() != null ? request.getCountry() : "Kenya");
        listing.setMainImageUrl(request.getMainImageUrl());
        listing.setImageUrls(request.getImageUrls());

        // Approval is automatic unless an admin turned review on. Either way a listing is only shown to clients
        // while it is promoted, so the promotion is what makes it visible.
        boolean review = settingsService.reviewRequired();
        listing.setStatus(review ? ListingStatus.PENDING : ListingStatus.ACTIVE);
        listing.setActive(!review);

        listing = saveListing(listing);

        log.info("New listing created ({}) by HOME_OWNER={}: listingId={}", listing.getStatus(), user.getId(), listing.getId());

        String message = review
                ? "Listing created. It will be reviewed first, and you can promote it once it is approved."
                : "Listing created and approved. Promote it to make it visible to customers.";
        return new ListingResponse(message, listing.getId(), listing.getTitle(), true);
    }

    private Listing createSpecificListing(ListingRequest request) {
        return switch (request.getCategory()) {
            case SHORT_TERM_RENTAL -> createShortTermRental(request);
            case LONG_TERM_RENTAL  -> createLongTermRental(request);
            case LAND_SALE         -> createLandSale(request);
            case HOUSE_SALE        -> createHouseSale(request);
            case LEASE             -> createLease(request);
        };
    }

    /**
     * Resolves what a listing's price actually means. The client can
     * specify it explicitly (e.g. a LEASE priced as a one-time TOTAL
     * instead of the usual PER_MONTH); if they don't, this derives a
     * sensible default from category — previously this was an unwritten,
     * unenforced convention (nothing in the API stated whether a number
     * meant "per night" or "total"), which is exactly the ambiguity this
     * field exists to remove.
     */
    private PriceUnit resolvePriceUnit(PriceUnit requested, ListingCategory category) {
        if (requested != null) {
            return requested;
        }
        return switch (category) {
            case SHORT_TERM_RENTAL -> PriceUnit.PER_NIGHT;
            case LONG_TERM_RENTAL, LEASE -> PriceUnit.PER_MONTH;
            case LAND_SALE, HOUSE_SALE -> PriceUnit.TOTAL;
        };
    }

    /**
     * Derives the base Listing.price/priceUnit from a ShortTermRental's
     * two real prices (pricePerDay, pricePerNight) — whichever is lower
     * wins, since that's the natural "starting from" figure for search
     * results and sorting. If only one is set, that one wins outright. If
     * neither is set, leaves price/priceUnit untouched (createShortTermRental
     * already rejects that case on create; on update, a listing that
     * already has valid values just keeps them).
     */
    private void applyPrimaryPriceFromShortTermRates(ShortTermRental st) {
        BigDecimal day = st.getPricePerDay();
        BigDecimal night = st.getPricePerNight();

        if (day != null && night != null) {
            if (day.compareTo(night) <= 0) {
                st.setPrice(day);
                st.setPriceUnit(PriceUnit.PER_DAY);
            } else {
                st.setPrice(night);
                st.setPriceUnit(PriceUnit.PER_NIGHT);
            }
        } else if (day != null) {
            st.setPrice(day);
            st.setPriceUnit(PriceUnit.PER_DAY);
        } else if (night != null) {
            st.setPrice(night);
            st.setPriceUnit(PriceUnit.PER_NIGHT);
        }
    }

    private ShortTermRental createShortTermRental(ListingRequest r) {
        if (r.getPricePerDay() == null && r.getPricePerNight() == null) {
            throw new IllegalArgumentException(
                "Short-term rentals require at least one of pricePerDay or pricePerNight.");
        }
        ShortTermRental st = new ShortTermRental();
        st.setPricePerDay(r.getPricePerDay());
        st.setPricePerNight(r.getPricePerNight());
        st.setCancellationPolicy(r.getCancellationPolicy());
        st.setMaxGuests(r.getMaxGuests() != null ? r.getMaxGuests() : 1);
        st.setBedrooms(r.getBedrooms() != null ? r.getBedrooms() : 1);
        st.setBathrooms(r.getBathrooms() != null ? r.getBathrooms() : 1);
        st.setHasWifi(Boolean.TRUE.equals(r.getHasWifi()));
        st.setHasKitchen(Boolean.TRUE.equals(r.getHasKitchen()));
        st.setAmenities(r.getAmenities() != null ? r.getAmenities() : new ArrayList<>());
        return st;
    }

    private LongTermRental createLongTermRental(ListingRequest r) {
        LongTermRental lt = new LongTermRental();
        lt.setMinLeaseMonths(r.getMinLeaseMonths() != null ? r.getMinLeaseMonths() : 6);
        lt.setFurnished(Boolean.TRUE.equals(r.getFurnished()));
        lt.setTenantRequirements(r.getTenantRequirements());
        return lt;
    }

    private LandSale createLandSale(ListingRequest r) {
        LandSale ls = new LandSale();
        ls.setSizeInAcres(r.getSizeInAcres() != null ? r.getSizeInAcres() : 0.0);
        ls.setLandUseType(r.getLandUseType());
        ls.setHasTitleDeed(Boolean.TRUE.equals(r.getHasTitleDeed()));
        return ls;
    }

    private HouseSale createHouseSale(ListingRequest r) {
        HouseSale hs = new HouseSale();
        hs.setBedrooms(r.getBedrooms() != null ? r.getBedrooms() : 0);
        hs.setBathrooms(r.getBathrooms() != null ? r.getBathrooms() : 0);
        hs.setFloors(r.getFloors() != null ? r.getFloors() : 1);
        hs.setPlotSize(r.getPlotSize() != null ? r.getPlotSize() : 0.0);
        hs.setHasGarage(Boolean.TRUE.equals(r.getHasGarage()));
        hs.setPropertyType(r.getPropertyType());
        return hs;
    }

    private Lease createLease(ListingRequest r) {
        Lease lease = new Lease();
        lease.setLeaseDurationMonths(r.getLeaseDurationMonths() != null ? r.getLeaseDurationMonths() : 12);
        lease.setDepositAmount(r.getDepositAmount());
        lease.setLeaseTerms(r.getLeaseTerms());
        lease.setRenewable(Boolean.TRUE.equals(r.getRenewable()));
        return lease;
    }

    // ====================== UPDATE ======================

    /** Same fix as createListing — try/catch(Exception) that logged with a
     *  trailing throwable and re-wrapped everything into a generic
     *  RuntimeException removed; ownership check now throws
     *  AccessDeniedException (403) instead of a generic RuntimeException
     *  (400). */
    public ListingResponse updateListing(String id, ListingUpdateRequest request, String userId) {
        return updateListing(id, request, userId, List.of());
    }

    /**
     * addedImageUrls are pictures uploaded in this same request. They are
     * appended to the list the owner sends (or to the current list when the
     * request does not mention imageUrls), instead of replacing it, so adding
     * a photo no longer wipes the existing ones. Images dropped from the list
     * are deleted from storage once the listing is saved.
     */
    @Transactional
    public ListingResponse updateListing(String id, ListingUpdateRequest request, String userId,
                                         List<String> addedImageUrls) {
        Listing existing = (Listing) getListingById(id);
        if (!existing.getOwnerId().equals(userId)) {
            throw new AccessDeniedException("You can only update your own listings");
        }

        if (request.getTitle() != null) existing.setTitle(request.getTitle());
        if (request.getDescription() != null) existing.setDescription(request.getDescription());
        if (request.getPrice() != null) existing.setPrice(request.getPrice());
        if (request.getPriceUnit() != null) existing.setPriceUnit(request.getPriceUnit());
        if (request.getLatitude() != null) existing.setLatitude(request.getLatitude());
        if (request.getLongitude() != null) existing.setLongitude(request.getLongitude());
        if (request.getAddress() != null) existing.setAddress(request.getAddress());
        if (request.getCity() != null) existing.setCity(request.getCity());
        if (request.getCountry() != null) existing.setCountry(request.getCountry());
        if (request.getCategory() != null) existing.setCategory(request.getCategory());

        List<String> before = existing.getImageUrls() == null ? new ArrayList<>() : new ArrayList<>(existing.getImageUrls());
        boolean imagesTouched = request.getImageUrls() != null || (addedImageUrls != null && !addedImageUrls.isEmpty());
        List<String> after = before;
        if (imagesTouched) {
            LinkedHashSet<String> merged = new LinkedHashSet<>(request.getImageUrls() != null ? request.getImageUrls() : before);
            if (addedImageUrls != null) {
                merged.addAll(addedImageUrls);
            }
            after = new ArrayList<>(merged);
            if (after.size() > imageStorage.maxImagesPerListing()) {
                throw new IllegalArgumentException(
                        "A listing can have at most " + imageStorage.maxImagesPerListing() + " images.");
            }
            imageStorage.assertOwned(after, userId);
            existing.setImageUrls(after);
        }

        if (request.getMainImageUrl() != null && !request.getMainImageUrl().isBlank()) {
            imageStorage.assertOwned(List.of(request.getMainImageUrl()), userId);
            existing.setMainImageUrl(request.getMainImageUrl());
        }
        if (imagesTouched) {
            String main = existing.getMainImageUrl();
            boolean mainLost = main == null || main.isBlank()
                    || (imageStorage.fileIdFromUrl(main) != null && !after.contains(main));
            if (mainLost) {
                existing.setMainImageUrl(after.isEmpty() ? null : after.get(0));
            }
        }

        updateSpecificFields(existing, request);
        Listing saved = saveListing(existing);

        if (imagesTouched) {
            List<String> removed = new ArrayList<>(before);
            removed.removeAll(after);
            imageStorage.deleteOwnedByUrls(removed, userId);
        }

        log.info("Listing updated: {} by user {}", saved.getId(), userId);

        return new ListingResponse("Listing updated successfully", saved.getId(), saved.getTitle(), true);
    }

    // ====================== SAVE ======================

    public Listing saveListing(Listing listing) {
        return switch (listing) {
            case ShortTermRental st -> shortTermRentalRepository.save(st);
            case LongTermRental  lt -> longTermRentalRepository.save(lt);
            case LandSale        ls -> landSaleRepository.save(ls);
            case HouseSale       hs -> houseSaleRepository.save(hs);
            case Lease           l  -> leaseRepository.save(l);
            default -> throw new IllegalArgumentException("Unknown listing type: " + listing.getClass().getSimpleName());
        };
    }

    // ====================== IMAGES ======================

    /** Stores the files and returns their URLs. All or nothing. Used by POST /listings/upload-images. */
    public List<String> uploadImages(List<MultipartFile> files, String ownerId) {
        return imageStorage.storeAll(files, ownerId).stream().map(StoredImage::url).toList();
    }

    /** Adds pictures to an existing listing. */
    @Transactional
    public ImageListResponse addImages(String listingId, List<MultipartFile> files, String userId) {
        Listing listing = ownedListing(listingId, userId);
        List<String> urls = listing.getImageUrls() == null ? new ArrayList<>() : new ArrayList<>(listing.getImageUrls());
        long incoming = files == null ? 0 : files.stream().filter(f -> f != null && !f.isEmpty()).count();
        if (urls.size() + incoming > imageStorage.maxImagesPerListing()) {
            throw new IllegalArgumentException(
                    "A listing can have at most " + imageStorage.maxImagesPerListing() + " images.");
        }
        List<StoredImage> stored = imageStorage.storeAll(files, userId);
        try {
            stored.forEach(s -> urls.add(s.url()));
            listing.setImageUrls(urls);
            if (isBlank(listing.getMainImageUrl()) && !urls.isEmpty()) {
                listing.setMainImageUrl(urls.get(0));
            }
            saveListing(listing);
        } catch (RuntimeException e) {
            stored.forEach(s -> imageStorage.delete(s.fileId()));
            throw e;
        }
        return imageList(listing);
    }

    /** Removes one picture from a listing and from storage. */
    @Transactional
    public ImageListResponse removeImage(String listingId, String fileId, String userId) {
        Listing listing = ownedListing(listingId, userId);
        String url = findImageUrl(listing, fileId);
        List<String> urls = new ArrayList<>(listing.getImageUrls());
        urls.remove(url);
        listing.setImageUrls(urls);
        if (url.equals(listing.getMainImageUrl())) {
            listing.setMainImageUrl(urls.isEmpty() ? null : urls.get(0));
        }
        saveListing(listing);
        imageStorage.deleteOwnedByUrls(List.of(url), userId);
        return imageList(listing);
    }

    @Transactional
    public ImageListResponse setCoverImage(String listingId, String fileId, String userId) {
        Listing listing = ownedListing(listingId, userId);
        listing.setMainImageUrl(findImageUrl(listing, fileId));
        saveListing(listing);
        return imageList(listing);
    }

    /**
     * Puts the listed images first, in the given order. Images the list does
     * not mention keep their current order after them.
     */
    @Transactional
    public ImageListResponse reorderImages(String listingId, List<String> fileIds, String userId) {
        Listing listing = ownedListing(listingId, userId);
        LinkedHashSet<String> ordered = new LinkedHashSet<>();
        for (String fileId : fileIds) {
            ordered.add(findImageUrl(listing, fileId));
        }
        ordered.addAll(listing.getImageUrls());
        listing.setImageUrls(new ArrayList<>(ordered));
        saveListing(listing);
        return imageList(listing);
    }

    private Listing ownedListing(String listingId, String userId) {
        Listing listing = (Listing) getListingById(listingId);
        if (!listing.getOwnerId().equals(userId)) {
            throw new AccessDeniedException("You can only change the images of your own listings");
        }
        if (listing.isDeleted()) {
            throw new IllegalArgumentException("Listing has been deleted");
        }
        return listing;
    }

    private String findImageUrl(Listing listing, String fileId) {
        if (listing.getImageUrls() != null) {
            for (String url : listing.getImageUrls()) {
                if (fileId != null && fileId.equals(imageStorage.fileIdFromUrl(url))) {
                    return url;
                }
            }
        }
        throw new NotFoundException("That image is not part of this listing.");
    }

    private ImageListResponse imageList(Listing listing) {
        return new ImageListResponse(listing.getMainImageUrl(),
                listing.getImageUrls() == null ? List.of() : listing.getImageUrls());
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }

    // ====================== GET ======================

    /** Not-found now maps to a proper 404 via NotFoundException, instead of
     *  a generic RuntimeException (400) — consistent with AdminService's
     *  identical lookup. */
    public Object getListingById(String id) {
        return shortTermRentalRepository.findById(id)
                .map(l -> (Object) l)
                .or(() -> longTermRentalRepository.findById(id).map(l -> (Object) l))
                .or(() -> landSaleRepository.findById(id).map(l -> (Object) l))
                .or(() -> houseSaleRepository.findById(id).map(l -> (Object) l))
                .or(() -> leaseRepository.findById(id).map(l -> (Object) l))
                .orElseThrow(() -> new NotFoundException("Listing not found"));
    }

    // ====================== UPDATE SPECIFIC FIELDS ======================

    private void updateSpecificFields(Listing listing, ListingUpdateRequest request) {
        if (listing instanceof ShortTermRental st) updateShortTermRental(st, request);
        else if (listing instanceof LongTermRental lt) updateLongTermRental(lt, request);
        else if (listing instanceof LandSale ls) updateLandSale(ls, request);
        else if (listing instanceof HouseSale hs) updateHouseSale(hs, request);
        else if (listing instanceof Lease lease) updateLease(lease, request);
    }

    private void updateShortTermRental(ShortTermRental st, ListingUpdateRequest r) {
        if (r.getMaxGuests() != null) st.setMaxGuests(r.getMaxGuests());
        if (r.getBedrooms() != null) st.setBedrooms(r.getBedrooms());
        if (r.getBathrooms() != null) st.setBathrooms(r.getBathrooms());
        if (r.getHasWifi() != null) st.setHasWifi(r.getHasWifi());
        if (r.getHasKitchen() != null) st.setHasKitchen(r.getHasKitchen());
        if (r.getAmenities() != null) st.setAmenities(r.getAmenities());
        if (r.getPricePerDay() != null) st.setPricePerDay(r.getPricePerDay());
        if (r.getPricePerNight() != null) st.setPricePerNight(r.getPricePerNight());
        if (r.getCancellationPolicy() != null) st.setCancellationPolicy(r.getCancellationPolicy());
        // Re-derive the base price/priceUnit whenever either rate changes,
        // same logic as on create.
        if (r.getPricePerDay() != null || r.getPricePerNight() != null) {
            applyPrimaryPriceFromShortTermRates(st);
        }
    }

    private void updateLongTermRental(LongTermRental lt, ListingUpdateRequest r) {
        if (r.getMinLeaseMonths() != null) lt.setMinLeaseMonths(r.getMinLeaseMonths());
        if (r.getFurnished() != null) lt.setFurnished(r.getFurnished());
        if (r.getTenantRequirements() != null) lt.setTenantRequirements(r.getTenantRequirements());
    }

    private void updateLandSale(LandSale ls, ListingUpdateRequest r) {
        if (r.getSizeInAcres() != null) ls.setSizeInAcres(r.getSizeInAcres());
        if (r.getLandUseType() != null) ls.setLandUseType(r.getLandUseType());
        if (r.getHasTitleDeed() != null) ls.setHasTitleDeed(r.getHasTitleDeed());
    }

    private void updateHouseSale(HouseSale hs, ListingUpdateRequest r) {
        if (r.getBedrooms() != null) hs.setBedrooms(r.getBedrooms());
        if (r.getBathrooms() != null) hs.setBathrooms(r.getBathrooms());
        if (r.getFloors() != null) hs.setFloors(r.getFloors());
        if (r.getPlotSize() != null) hs.setPlotSize(r.getPlotSize());
        if (r.getHasGarage() != null) hs.setHasGarage(r.getHasGarage());
        if (r.getPropertyType() != null) hs.setPropertyType(r.getPropertyType());
    }

    private void updateLease(Lease lease, ListingUpdateRequest r) {
        if (r.getLeaseDurationMonths() != null) lease.setLeaseDurationMonths(r.getLeaseDurationMonths());
        if (r.getDepositAmount() != null) lease.setDepositAmount(r.getDepositAmount());
        if (r.getLeaseTerms() != null) lease.setLeaseTerms(r.getLeaseTerms());
        if (r.getRenewable() != null) lease.setRenewable(r.getRenewable());
    }

    // ====================== DELETE ======================

    /** Ownership checks below now throw AccessDeniedException (403)
     *  instead of a generic RuntimeException (400) — state-conflict checks
     *  ("already deleted", "already archived") stay as RuntimeException
     *  (400), consistent with the equivalent checks in AdminService. */
    @Transactional
    public String deleteListing(String id, String userId) {
        Listing listing = (Listing) getListingById(id);
        if (!listing.getOwnerId().equals(userId)) {
            throw new AccessDeniedException("You can only delete your own listings");
        }
        if (listing.isDeleted()) {
            throw new RuntimeException("Listing has already been deleted");
        }
        listing.setDeleted(true);
        listing.setDeletedAt(LocalDateTime.now());
        listing.setActive(false);
        saveListing(listing);
        return "Listing deleted successfully";
    }

    @Transactional
    public String archiveListing(String id, String userId) {
        Listing listing = (Listing) getListingById(id);
        if (!listing.getOwnerId().equals(userId)) {
            throw new AccessDeniedException("You can only archive your own listings");
        }
        if (listing.isDeleted()) {
            throw new RuntimeException("Listing has been deleted and cannot be archived");
        }
        if (listing.isArchived()) {
            throw new RuntimeException("Listing is already archived");
        }
        listing.setArchived(true);
        listing.setActive(false);
        saveListing(listing);
        return "Listing archived successfully";
    }

    @Transactional
    public String unarchiveListing(String id, String userId) {
        Listing listing = (Listing) getListingById(id);
        if (!listing.getOwnerId().equals(userId)) {
            throw new AccessDeniedException("You can only unarchive your own listings");
        }
        if (listing.isDeleted()) {
            throw new RuntimeException("Listing has been deleted and cannot be unarchived");
        }
        if (!listing.isArchived()) {
            throw new RuntimeException("Listing is not archived — nothing to unarchive");
        }
        listing.setArchived(false);
        listing.setActive(true);
        saveListing(listing);
        return "Listing unarchived successfully";
    }

    // ====================== DISCOVERY ======================

    public List<ShortTermRental> getShortTermRentals(String city) {
        if (city == null || city.trim().isEmpty()) {
            return shortTermRentalRepository.findAll().stream()
                    .filter(l -> l.isPromoted()
                            && l.getPromotionEndDate() != null
                            && l.getPromotionEndDate().isAfter(LocalDateTime.now()))
                    .toList();
        }
        return shortTermRentalRepository.findByCityAndActiveTrue(city).stream()
                .filter(l -> l.isPromoted()
                        && l.getPromotionEndDate() != null
                        && l.getPromotionEndDate().isAfter(LocalDateTime.now()))
                .toList();
    }

    public List<?> getListingsByOwner(String ownerId, ListingCategory category) {
        if (ownerId == null || ownerId.trim().isEmpty()) {
            return List.of();
        }

        if (category == null) {
            List<Object> allListings = new ArrayList<>();
            allListings.addAll(shortTermRentalRepository.findByOwnerId(ownerId));
            allListings.addAll(longTermRentalRepository.findByOwnerId(ownerId));
            allListings.addAll(landSaleRepository.findByOwnerId(ownerId));
            allListings.addAll(houseSaleRepository.findByOwnerId(ownerId));
            allListings.addAll(leaseRepository.findByOwnerId(ownerId));
            return allListings;
        }

        return switch (category) {
            case SHORT_TERM_RENTAL -> shortTermRentalRepository.findByOwnerId(ownerId);
            case LONG_TERM_RENTAL  -> longTermRentalRepository.findByOwnerId(ownerId);
            case LAND_SALE         -> landSaleRepository.findByOwnerId(ownerId);
            case HOUSE_SALE        -> houseSaleRepository.findByOwnerId(ownerId);
            case LEASE             -> leaseRepository.findByOwnerId(ownerId);
        };
    }

    /**
     * Builds one Mongo Query with whichever of city / price-range /
     * free-text filters were supplied, applied consistently across every
     * listing category. Previously, city filtering only worked at the
     * query level for SHORT_TERM_RENTAL — every other category loaded its
     * entire collection via findAll() and relied on an in-memory loop to
     * filter by city (the same inconsistency the earlier LocationService
     * fix addressed for a different endpoint). This is shared by both
     * searchListings and getMyListings below.
     */
    private Query buildListingQuery(String city, Double minPrice, Double maxPrice, String textQuery) {
        Query query = new Query();

        if (city != null && !city.isBlank()) {
            query.addCriteria(Criteria.where("city").regex(Pattern.quote(city.trim()), "i"));
        }

        if (minPrice != null && maxPrice != null) {
            // Must be BigDecimal, not a raw Double: price is explicitly
            // mapped as Decimal128 (@Field(targetType = FieldType.DECIMAL128)
            // on Listing.price), and Spring Data MongoDB only has a
            // registered converter from BigDecimal -> Decimal128, not from
            // Double -> Decimal128 directly. Passing a raw Double here
            // throws "Failed to convert from type [java.lang.Double] to
            // type [org.bson.types.Decimal128]" once that explicit typing
            // is in place.
            query.addCriteria(Criteria.where("price").gte(BigDecimal.valueOf(minPrice)).lte(BigDecimal.valueOf(maxPrice)));
        } else if (minPrice != null) {
            query.addCriteria(Criteria.where("price").gte(BigDecimal.valueOf(minPrice)));
        } else if (maxPrice != null) {
            query.addCriteria(Criteria.where("price").lte(BigDecimal.valueOf(maxPrice)));
        }

        if (textQuery != null && !textQuery.isBlank()) {
            String pattern = Pattern.quote(textQuery.trim());
            query.addCriteria(new Criteria().orOperator(
                    Criteria.where("title").regex(pattern, "i"),
                    Criteria.where("description").regex(pattern, "i")
            ));
        }

        return query;
    }

    /** Runs the given query against one category's collection, or all five
     *  if category is null — one database round trip per category
     *  involved, instead of loading every category into memory and
     *  filtering in the JVM. */
    private List<Object> findAcrossCategories(ListingCategory category, Query query) {
        if (category != null) {
            return findByCategory(category, query);
        }
        List<Object> results = new ArrayList<>();
        results.addAll(mongoTemplate.find(query, ShortTermRental.class));
        results.addAll(mongoTemplate.find(query, LongTermRental.class));
        results.addAll(mongoTemplate.find(query, LandSale.class));
        results.addAll(mongoTemplate.find(query, HouseSale.class));
        results.addAll(mongoTemplate.find(query, Lease.class));
        return results;
    }

    private List<Object> findByCategory(ListingCategory category, Query query) {
        return switch (category) {
            case SHORT_TERM_RENTAL -> new ArrayList<>(mongoTemplate.find(query, ShortTermRental.class));
            case LONG_TERM_RENTAL  -> new ArrayList<>(mongoTemplate.find(query, LongTermRental.class));
            case LAND_SALE         -> new ArrayList<>(mongoTemplate.find(query, LandSale.class));
            case HOUSE_SALE        -> new ArrayList<>(mongoTemplate.find(query, HouseSale.class));
            case LEASE             -> new ArrayList<>(mongoTemplate.find(query, Lease.class));
        };
    }

    /**
     * Public listing search. Filters by any combination of free-text query
     * (title/description, case-insensitive substring), category, city, and
     * price range. This replaces the old, separate "get listings by
     * category" endpoint entirely — every one of its use cases is just
     * this method with category set and everything else left blank, so
     * keeping both was redundant.
     *
     * Always restricted to publicly visible listings (not deleted, not
     * archived, not rejected, actively promoted) — the same rule
     * isListingVisible used to apply after loading candidates into memory,
     * now enforced at the database query level instead.
     */
    public List<?> searchListings(String query, ListingCategory category, Double minPrice, Double maxPrice, String city) {
        Query mongoQuery = buildListingQuery(city, minPrice, maxPrice, query);
        mongoQuery.addCriteria(Criteria.where("deleted").is(false));
        mongoQuery.addCriteria(Criteria.where("archived").is(false));
        mongoQuery.addCriteria(Criteria.where("status").ne(ListingStatus.REJECTED));
        mongoQuery.addCriteria(Criteria.where("isPromoted").is(true));
        mongoQuery.addCriteria(Criteria.where("promotionEndDate").gt(LocalDateTime.now()));

        return findAcrossCategories(category, mongoQuery);
    }

    // ====================== MY LISTINGS ======================

    /**
     * Filterable by everything searchListings supports (category, city,
     * price range, free-text query), scoped to the caller's own listings
     * via ownerId — plus an exact status filter, which searchListings
     * doesn't have since it only ever shows visible/promoted listings
     * regardless of status. "My listings" needs to show PENDING/REJECTED/
     * ACTIVE ones too, since checking on unpromoted listings is the whole
     * point of this endpoint.
     */
    public List<MyListingResponse> getMyListings(
            String ownerId,
            ListingStatus statusFilter,
            ListingCategory category,
            String city,
            Double minPrice,
            Double maxPrice,
            String query) {
        if (ownerId == null || ownerId.trim().isEmpty()) {
            return List.of();
        }

        Query mongoQuery = buildListingQuery(city, minPrice, maxPrice, query);
        mongoQuery.addCriteria(Criteria.where("ownerId").is(ownerId));
        // A deleted listing is invisible to its owner too.
        mongoQuery.addCriteria(Criteria.where("deleted").ne(true));
        // Archiving sets the archived flag and leaves the review status alone, so the Archived filter reads the flag, and
        // every other filter leaves archived listings out. Otherwise an archived listing is nowhere on the Archived tab.
        if (statusFilter == ListingStatus.ARCHIVED) {
            mongoQuery.addCriteria(Criteria.where("archived").is(true));
        } else if (statusFilter != null) {
            mongoQuery.addCriteria(Criteria.where("status").is(statusFilter));
            mongoQuery.addCriteria(Criteria.where("archived").ne(true));
        }

        List<Object> rawListings = findAcrossCategories(category, mongoQuery);
        List<MyListingResponse> result = new ArrayList<>();

        for (Object obj : rawListings) {
            if (obj instanceof Listing listing) {
                result.add(mapToMyListingResponse(listing));
            }
        }
        return result;
    }

    private MyListingResponse mapToMyListingResponse(Listing listing) {
        Integer daysRemaining = null;
        if (listing.isPromoted() && listing.getPromotionEndDate() != null) {
            long days = java.time.temporal.ChronoUnit.DAYS.between(LocalDateTime.now(), listing.getPromotionEndDate());
            daysRemaining = (days > 0) ? (int) days : 0;
        }

        MyListingResponse resp = new MyListingResponse();
        resp.setId(listing.getId());
        resp.setTitle(listing.getTitle());
        resp.setDescription(listing.getDescription());
        resp.setCategory(listing.getCategory());
        // An archived listing shows as archived, so the app offers Restore instead of Archive.
        resp.setStatus(listing.isArchived() ? ListingStatus.ARCHIVED : listing.getStatus());
        resp.setPrice(listing.getPrice());
        resp.setPriceUnit(listing.getPriceUnit());
        if (listing instanceof ShortTermRental st) {
            resp.setPricePerDay(st.getPricePerDay());
            resp.setPricePerNight(st.getPricePerNight());
        }
        resp.setCurrency(listing.getCurrency());
        resp.setCity(listing.getCity());
        resp.setMainImageUrl(listing.getMainImageUrl());
        resp.setImageUrls(listing.getImageUrls());
        resp.setPromoted(listing.isPromoted());
        resp.setPromotionEndDate(listing.getPromotionEndDate());
        resp.setDaysRemaining(daysRemaining);
        resp.setCreatedAt(listing.getCreatedAt());
        resp.setUpdatedAt(listing.getUpdatedAt());

        return resp;
    }
}