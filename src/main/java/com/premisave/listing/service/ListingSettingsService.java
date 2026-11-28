package com.premisave.listing.service;

import com.premisave.listing.entity.ListingSettings;
import com.premisave.listing.repository.ListingSettingsRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;

/** Reads and changes the marketplace settings. A missing row means every setting is at its default. */
@Slf4j
@Service
@RequiredArgsConstructor
public class ListingSettingsService {

    private final ListingSettingsRepository repository;
    private final MongoTemplate mongo;

    public ListingSettings get() {
        return repository.findById(ListingSettings.ID).orElseGet(ListingSettings::new);
    }

    /** True when an admin has to approve new listings before they can be promoted. */
    public boolean reviewRequired() {
        return get().isReviewRequired();
    }

    /**
     * Turns the review on or off. It changes only the fields of the one settings row, creating the row the first time, so the
     * change does not depend on how an older copy of the row was stored.
     */
    public ListingSettings setReviewRequired(boolean required, String adminId) {
        Query row = Query.query(Criteria.where("_id").is(ListingSettings.ID));
        Update change = new Update()
                .set("reviewRequired", required)
                .set("updatedBy", adminId)
                .set("updatedAt", LocalDateTime.now());
        mongo.upsert(row, change, ListingSettings.class);
        log.info("Listing review {} by {}", required ? "turned on" : "turned off", adminId);
        return get();
    }
}
