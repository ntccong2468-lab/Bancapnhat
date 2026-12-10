package com.vncode.app.integration.ozon;

import com.google.gson.JsonObject;
import com.vncode.app.features.kiz.status.Kn3Mark;
import com.vncode.app.features.kiz.status.OzonKn3Protocol;
import com.vncode.app.features.license.LicenseModels.Permission;
import com.vncode.app.features.license.LicenseRuntime;
import com.vncode.app.integration.listing.ListingIdentity;
import com.vncode.app.models.Shop;
import com.vncode.app.features.kiz.KizSourceSelection;
import java.io.IOException;
import java.util.*;

/** Assembly is allowed only after Ozon confirms the exact reserved marks, not after a local print. */
final class OzonAcceptanceKizService {
    static final String OPTIONAL_AFTER_ACCEPTANCE = "optional_kiz_after_acceptance";
    // A bad stock file must not monopolize an entire receipt batch. Resume through
    // the same durable job on the next automatic pass, never a cached manual target.
    static final int MAX_MARK_ATTEMPTS = 8;
    private static final long REPLACEMENT_WINDOW_NANOS = java.time.Duration.ofSeconds(45).toNanos();
    private final OzonExemplarJobRepository jobs;
    OzonAcceptanceKizService(OzonExemplarJobRepository jobs) { this.jobs=jobs; }

    /** A refused optional mark must not block a shipment Ozon explicitly permits without it. */
    OzonPostingDto prepareForReceipt(Shop shop,OzonPostingDto posting,OzonApiClient api,KizSourceSelection sources)throws IOException {
        return prepareForReceipt(shop,posting,api,sources,false);
    }

    OzonPostingDto prepareForReceipt(Shop shop,OzonPostingDto posting,OzonApiClient api,
                                    KizSourceSelection sources,boolean mandatoryOnly)throws IOException {
        try{
            if (mandatoryOnly && OzonRequirementGuard.requiresShippingKiz(posting)) {
                ensureRequired(shop,posting,api,sources,Set.copyOf(posting.requirements().mandatoryMarkProductIds()));
            } else ensure(shop,posting,api,sources);
        }
        catch(IOException|OzonRequirementGuard.MissingMappingException failure){
            if(!posting.requirements().mandatoryMarkProductIds().isEmpty()||!optionalFailure(failure))throw failure;
            ListingIdentity.require(shop);
            var raw=api.getPosting(posting.postingNumber(),true,true);
            var fresh=OzonJson.requirePostingDetail(raw,posting.postingNumber()).withTrackingOwner(api.syncOwnerFingerprint(shop.getId()));
            var detail=OzonJson.object(raw,"result");if(detail.isEmpty())detail=raw;
            var mandatory=OzonJson.object(detail,"requirements").get("products_requiring_mandatory_mark");
            if(mandatory==null||!mandatory.isJsonArray()||!mandatory.getAsJsonArray().isEmpty()
                    ||!fresh.canShip()||!"awaiting_packaging".equals(fresh.status())
                    ||!fresh.orderId().equals(posting.orderId())||!fresh.warehouseId().equals(posting.warehouseId())
                    ||!sameProducts(posting,fresh))throw failure;
            jobs.logAction(shop.getId(),"accept_kiz_optional",posting.postingNumber(),"skipped",
                    failure instanceof OzonRequirementGuard.MissingMappingException?"KIZ_GTIN_MAPPING_MISSING":failure.getMessage(),null);
            new OzonPostingRepository().upsertDetail(shop.getId(),fresh);
            return fresh;
        }
        return OzonJson.requirePostingDetail(api.getPosting(posting.postingNumber(),true,true),posting.postingNumber())
                .withTrackingOwner(api.syncOwnerFingerprint(shop.getId()));
    }
    private static boolean optionalFailure(Exception failure){
        if(failure instanceof OzonRequirementGuard.MissingMappingException)return true;
        return Set.of("OZON_ACCEPT_KIZ_REJECTED","OZON_ACCEPT_KIZ_STOCK_REQUIRED","OZON_ACCEPT_KIZ_SOURCE_REQUIRED")
                .contains(Objects.requireNonNullElse(failure.getMessage(),""));
    }
    private static boolean sameProducts(OzonPostingDto left,OzonPostingDto right){
        var a=new TreeMap<String,Integer>();var b=new TreeMap<String,Integer>();
        left.items().forEach(item->a.merge(item.productId()+"/"+item.sku(),item.quantity(),Math::addExact));
        right.items().forEach(item->b.merge(item.productId()+"/"+item.sku(),item.quantity(),Math::addExact));
        return a.equals(b);
    }

    static boolean requiredBeforeAccept(Shop shop,OzonPostingDto posting) {
        return requiredBeforeAccept(shop,posting,null);
    }
    static boolean requiredBeforeAccept(Shop shop,OzonPostingDto posting,KizSourceSelection sources) {
        if(!posting.requirements().mandatoryMarkProductIds().isEmpty())return true;
        // Ozon describes this list as *possible* marking, not a requirement.
        // An explicit no-source choice must not turn every optional SKU into a
        // blocking mandatory mark. The server still decides whether to accept it.
        if(sources!=null&&!sources.anySelected())return false;
        var optional=new HashSet<>(posting.requirements().optionalMarkProductIds());
        if(optional.isEmpty())return false;
        var exempt=new OzonProductKizPolicyRepository().findExemptSkus(shop.getId());
        return posting.items().stream().anyMatch(item->optional.contains(item.productId())&&!exempt.contains(item.sku()));
    }
    void ensure(Shop shop,OzonPostingDto posting,OzonApiClient api)throws IOException {
        ensure(shop,posting,api,null);
    }
    void ensure(Shop shop,OzonPostingDto posting,OzonApiClient api,KizSourceSelection sources)throws IOException {
        if(!requiredBeforeAccept(shop,posting,sources))return;
        ensureRequired(shop,posting,api,sources);
    }

    /** A separate, confirmed operation for an accepted posting. It never submits a shipment. */
    void assignAfterAcceptance(Shop shop,String number,OzonApiClient api,KizSourceSelection sources)throws IOException {
        ListingIdentity.require(shop);LicenseRuntime.require(Permission.PACKING);
        var response=api.getPosting(number,true,true);
        var posting=OzonJson.requirePostingDetail(response,number).withTrackingOwner(api.syncOwnerFingerprint(shop.getId()));
        if(!"awaiting_deliver".equals(posting.status()))throw new IOException("OZON_ACCEPT_KIZ_POSTING_NOT_READY");
        var detail=OzonJson.object(response,"result");if(detail.isEmpty())detail=response;
        var requirements=OzonJson.object(detail,"requirements");
        var optional=OzonJson.object(detail,"optional").get("products_with_possible_mandatory_mark");
        if(optional==null)optional=requirements.get("products_requiring_optional_mark");
        if(!OzonUnitShipService.validMarkIds(requirements.get("products_requiring_mandatory_mark"))
                ||optional!=null&&!OzonUnitShipService.validMarkIds(optional))
            throw new IOException("OZON_ACCEPT_KIZ_REQUIREMENTS_UNVERIFIED");
        var mandatory=Set.copyOf(posting.requirements().mandatoryMarkProductIds());
        var possible=Set.copyOf(posting.requirements().optionalMarkProductIds());
        var exempt=new OzonProductKizPolicyRepository().findExemptSkus(shop.getId());
        var eligible=new HashSet<>(mandatory);
        posting.items().stream().filter(item->possible.contains(item.productId())&&!exempt.contains(item.sku()))
                .map(OzonPostingItemDto::productId).forEach(eligible::add);
        var existing=jobs.find(shop.getId(),number);
        boolean previousOptionalAssignment=jobs.latestActionStatus(shop.getId(),OPTIONAL_AFTER_ACCEPTANCE,number)!=null;
        if(eligible.isEmpty()){
            // Ozon can stop advertising possible marking after submission. Only
            // reconcile an exact prior assignment in that case, without another set.
            if(!previousOptionalAssignment||existing==null||existing.stage()!=OzonExemplarJobStage.ACCEPTED
                    &&(existing.mutationAttemptedAt()==null||existing.mutationAttemptedAt().isBlank()))
                throw new IOException("OZON_ACCEPT_KIZ_NOT_APPLICABLE");
            new OzonPostingRepository().upsertDetail(shop.getId(),posting);
            verify(shop,posting,api,existing);
            return;
        }
        if(existing!=null&&existing.stage()==OzonExemplarJobStage.ACCEPTED){
            if(!OzonRequirementGuard.bindingsCover(posting,eligible,jobs.bindings(existing.id())))
                throw new IOException("OZON_ACCEPT_KIZ_EXISTING_MARKS");
            new OzonPostingRepository().upsertDetail(shop.getId(),posting);
            verify(shop,posting,api,existing);
            return;
        }
        if(mandatory.isEmpty()&&!previousOptionalAssignment)
            jobs.logAction(shop.getId(),OPTIONAL_AFTER_ACCEPTANCE,number,"optional",null,null);
        ensureRequired(shop,posting,api,sources,eligible);
    }
    /** Explicit paid print assignment: local print receipts never substitute for Ozon readback. */
    void confirmPurchasedForPrint(Shop shop,OzonPostingDto posting,OzonApiClient api,KizSourceSelection sources,
                                  boolean mandatoryOnly)throws IOException {
        ListingIdentity.require(shop);LicenseRuntime.require(Permission.PACKING);
        var job=jobs.find(shop.getId(),posting.postingNumber());
        if(!OzonPurchasedKizAssignment.required(shop,job,sources))return;
        if(OzonPurchasedKizAssignment.acceptedProof(shop,job))return;
        if(job.stage()==OzonExemplarJobStage.ACCEPTED){
            // Historical consumed slots cannot be reopened or submitted again. Only
            // exact read-only authoritative reconciliation can recover their proof.
            verify(shop,posting,api,job);
        }else{
            OzonPurchasedKizAssignment.requireCurrentPaidBindings(shop,posting,job,sources);
            var required=mandatoryOnly?Set.copyOf(posting.requirements().mandatoryMarkProductIds()):null;
            if(required!=null&&required.isEmpty())throw new IOException("OZON_ACCEPT_KIZ_REQUIREMENTS_UNVERIFIED");
            ensureRequired(shop,posting,api,sources,required);
        }
        job=jobs.find(shop.getId(),posting.postingNumber());
        OzonPurchasedKizAssignment.recordAcceptedReadback(shop,job);
        if(!OzonPurchasedKizAssignment.acceptedProof(shop,job))throw new IOException("OZON_ACCEPT_KIZ_PENDING");
    }
    /** A received posting can lose its optional-mark requirements; repair its exact held job anyway. */
    boolean repairRejectedForPrint(Shop shop,OzonPostingDto posting,OzonApiClient api,KizSourceSelection sources)throws IOException {
        var job=jobs.find(shop.getId(),posting.postingNumber());
        if(job==null||!Set.of("awaiting_packaging","awaiting_deliver").contains(posting.status()))return false;
        var bound=jobs.bindings(job.id());
        var marks=new com.vncode.app.features.kiz.status.Kn3Repository().read(shop,posting.postingNumber());
        boolean rejected=marks.stream().anyMatch(m->m.state()==Kn3Mark.State.REJECTED
                &&bound.stream().anyMatch(b->OzonAcceptanceKizReplacement.matches(b,m)));
        if(!rejected&&new OzonAcceptanceKizReplacement().active(shop,job)==null)return false;
        ListingIdentity.require(shop);LicenseRuntime.require(Permission.PACKING);
        new OzonPostingRepository().upsertDetail(shop.getId(),posting);
        var boundProducts=bound.stream().map(OzonExemplarJobRepository.KizBinding::productId)
                .collect(java.util.stream.Collectors.toSet());
        try{ensureRequired(shop,posting,api,sources,boundProducts);}
        catch(IOException failure){
            // A definitive refusal may still be printed locally with its exact held code.
            // Ambiguous submissions/pending verification must retain their recovery boundary.
            if(!optionalFailure(failure))throw failure;
        }
        return true;
    }
    private void ensureRequired(Shop shop,OzonPostingDto posting,OzonApiClient api,KizSourceSelection sources)throws IOException {
        ensureRequired(shop,posting,api,sources,null);
    }

    private void ensureRequired(Shop shop,OzonPostingDto posting,OzonApiClient api,KizSourceSelection sources,
                                Set<String> eligibleProducts)throws IOException {
        var terminal=jobs.find(shop.getId(),posting.postingNumber());
        if(terminal!=null&&terminal.stage()==OzonExemplarJobStage.ACCEPTED&&OzonPurchasedKizAssignment.required(shop,terminal,sources)){
            ListingIdentity.require(shop);LicenseRuntime.require(Permission.PACKING);
            if(!OzonPurchasedKizAssignment.acceptedProof(shop,terminal)){
                // A historical local PDF may already have consumed these slots.
                // Receipt/repair, like reprint, can only recover read-only proof.
                verify(shop,posting,api,terminal);
                OzonPurchasedKizAssignment.recordAcceptedReadback(shop,terminal);
            }
            return;
        }
        var replacements=new OzonAcceptanceKizReplacement();
        long started=System.nanoTime();
        for(int attempt=0;attempt<MAX_MARK_ATTEMPTS;attempt++) {
            if(Thread.currentThread().isInterrupted())throw new IOException("OZON_ACCEPT_KIZ_PENDING");
            try {
                var job=jobs.find(shop.getId(),posting.postingNumber());
                var ticket=replacements.active(shop,job);
                if(ticket==null&&job!=null){
                    var observed=new com.vncode.app.features.kiz.status.Kn3Repository().read(shop,posting.postingNumber());
                    var bound=jobs.bindings(job.id());
                    if(observed.stream().anyMatch(m->m.state()==Kn3Mark.State.REJECTED&&bound.stream().anyMatch(b->OzonAcceptanceKizReplacement.matches(b,m)))){
                        if(job.mutationAttemptedAt()!=null&&!job.mutationAttemptedAt().isBlank()){
                            verify(shop,posting,api,job);return;
                        }
                        throw detailedRejection(shop,posting,job,observed,OzonExemplarService.exemplarPayload(posting.postingNumber(),bound,true),"");
                    }
                }
                if(ticket!=null&&ticket.state().equals("PREPARED"))sendPreparedReplacement(shop,posting,api,job,ticket,replacements,sources);
                ensureOnce(shop,posting,api,sources,eligibleProducts);
                return;
            }catch(RejectedMarks failure){
                if(attempt+1==MAX_MARK_ATTEMPTS||System.nanoTime()-started>=REPLACEMENT_WINDOW_NANOS){
                    // Settle the last exact rejection without reserving an unused ninth code.
                    new com.vncode.app.features.kiz.status.Kn3Repository().observe(shop,posting.postingNumber(),failure.marks);
                    replacements.settle(shop,failure.job,failure.marks);
                    jobs.logAction(shop.getId(),"accept_kiz_auto_replace",posting.postingNumber(),"deferred","OZON_ACCEPT_KIZ_RETRY_LIMIT",null);
                    throw new OzonKizReplacementDeferredException();
                }
                OzonKizProgress.report(OzonKizProgress.Stage.REPLACE);
                if(!replacements.prepare(shop,posting,failure.job,failure.marks,failure.payload,failure.remoteAnchor,sources,jobs)){
                    if(!OzonPurchasedKizAssignment.rejectedDemand(shop,List.of(posting),sources).quantities().isEmpty())
                        throw new IOException("OZON_ACCEPT_KIZ_STOCK_REQUIRED",failure);
                    throw failure;
                }
            }
        }
        throw new IOException("OZON_ACCEPT_KIZ_RETRY_LIMIT");
    }
    private void ensureOnce(Shop shop,OzonPostingDto posting,OzonApiClient api,KizSourceSelection sources,
                            Set<String> eligibleProducts)throws IOException {
        if(sources!=null&&!sources.anySelected())throw new IOException("OZON_ACCEPT_KIZ_SOURCE_REQUIRED");
        ListingIdentity.require(shop);LicenseRuntime.require(Permission.PACKING);
        new OzonPostingRepository().upsertDetail(shop.getId(),posting);
        var prior=jobs.find(shop.getId(),posting.postingNumber());
        // Older/local print jobs can exist before the first accept_kiz action is logged.
        // Keep the mutation-attempt check below so an uncertain submission is reconciled.
        String action=Objects.requireNonNullElse(jobs.latestActionStatus(shop.getId(),"accept_kiz",posting.postingNumber()),"");
        if(prior!=null&&(!action.isBlank()&&!action.equals("rejected")
                || action.isBlank()&&prior.mutationAttemptedAt()!=null&&!prior.mutationAttemptedAt().isBlank())) {
            verify(shop,posting,api,prior);return;
        }
        var categorySkus=new HashSet<String>();
        if(sources==null||sources.sellerImported())categorySkus.addAll(OzonCategoryStock.categorySkus(shop.getId(),posting.items().stream().map(OzonPostingItemDto::sku).toList()));
        // Already reserved category bindings must remain valid even if the seller
        // selects another source on a later retry; they are never reallocated.
        categorySkus.addAll(OzonCategoryStock.reservedCategorySkus(shop.getId(),posting,prior));
        // Seller-imported category stock is independent of Catalog/SKU GTIN mappings.
        // Read those mappings only when bought stock may actually be used.
        var skuMappings=sources!=null&&!sources.purchased()?Map.<String,String>of():
                new OzonProductGtinMappingRepository().findResolvedBySku(shop.getId());
        var plan=OzonRequirementGuard.plan(posting,skuMappings,
                new OzonProductKizPolicyRepository().findExemptSkus(shop.getId()),categorySkus,eligibleProducts);
        var local=jobs.stageLocalForPrint(shop.getId(),plan,sources,()->{ListingIdentity.require(shop);LicenseRuntime.require(Permission.PACKING);},
                ()->OzonRequirementGuard.requireCurrentPurchasedMappings(shop.getId(),plan,sources),OzonPurchasedKizStock.purchaseIntent(shop,sources));
        var job=local.job();
        if(!local.ready())throw new IOException("OZON_ACCEPT_KIZ_STOCK_REQUIRED");
        OzonPurchasedKizAssignment.requireCurrentPaidBindings(shop,posting,job,sources);
        OzonKizProgress.report(OzonKizProgress.Stage.READ);
        var remote=api.createOrGetExemplars(OzonExemplarService.createRequest(posting));
        // Match IDs by product before replacing local print slots; KIZ reservations stay unchanged.
        var ids=OzonExemplarService.remoteExemplarIds(remote,plan);
        if(hasMarks(remote))throw new IOException("OZON_ACCEPT_KIZ_EXISTING_MARKS");
        jobs.persistRemoteExemplars(job,plan,ids);
        var bindings=jobs.bindings(job.id());
        OzonPurchasedKizAssignment.requireCurrentPaidBindings(shop,posting,job,sources);
        OzonKizProgress.report(OzonKizProgress.Stage.VALIDATE);
        var rawValidation=api.validateExemplars(OzonExemplarService.exemplarPayload(posting.postingNumber(),bindings,false));
        var validation=OzonExemplarJson.validation(rawValidation,bindings.size());
        if(validation.rejected())throw detailedRejection(shop,posting,job,validationMarks(posting,rawValidation,bindings),
                OzonExemplarService.exemplarPayload(posting.postingNumber(),bindings,true),"");
        if(!validation.allMarksPassed())throw new IOException("OZON_ACCEPT_KIZ_PENDING");
        var payload=OzonExemplarService.exemplarPayload(posting.postingNumber(),bindings,true);
        String fingerprint=ListingIdentity.hash(payload.toString());
        ListingIdentity.require(shop);LicenseRuntime.require(Permission.PACKING);
        OzonPurchasedKizAssignment.requireCurrentPaidBindings(shop,posting,job,sources);
        jobs.requireCurrentBindingsBeforeSend(shop,posting.postingNumber(),job.id());
        if(!jobs.tryBeginAction(shop.getId(),"accept_kiz",posting.postingNumber(),fingerprint)){
            verify(shop,posting,api,job);return;
        }
        if(job.stage()==OzonExemplarJobStage.VALIDATED)
            job=jobs.transition(job,OzonExemplarJobStage.SET_PENDING,fingerprint,null,true);
        try {
            api.setExemplars(payload);
            jobs.logAction(shop.getId(),"accept_kiz",posting.postingNumber(),"submitted",null,fingerprint);
            if(job.stage()==OzonExemplarJobStage.SET_PENDING)
                job=jobs.transition(job,OzonExemplarJobStage.VERIFYING,fingerprint,null,false);
        } catch(OzonApiException failure) {
            jobs.logAction(shop.getId(),"accept_kiz",posting.postingNumber(),failure.ambiguousMutation()?"ambiguous":"rejected",failure.safeErrorCode(),fingerprint);
            if(!failure.ambiguousMutation()&&job.stage()==OzonExemplarJobStage.SET_PENDING)
                jobs.transition(job,OzonExemplarJobStage.VALIDATED,fingerprint,failure.safeErrorCode(),false);
            // Keep every bound mark until authoritative readback; a timeout never releases stock.
            throw failure;
        }
        verify(shop,posting,api,job);
    }

    private void verify(Shop shop,OzonPostingDto posting,OzonApiClient api,OzonExemplarJob job)throws IOException {
        var bindings=jobs.bindings(job.id());
        if(bindings.isEmpty())throw new IOException("OZON_ACCEPT_KIZ_EXISTING_MARKS");
        var request=new JsonObject();request.addProperty("posting_number",posting.postingNumber());
        for(int attempt=0;attempt<8;attempt++) {
            ListingIdentity.require(shop);
            OzonKizProgress.report(OzonKizProgress.Stage.VERIFY);
            var raw=api.exemplarStatus(request);
            var marks=OzonKn3Protocol.parse(posting.postingNumber(),raw);
            boolean identitiesMatch=marks.size()==bindings.size()&&bindings.stream().allMatch(binding->
                    marks.stream().anyMatch(mark->OzonAcceptanceKizReplacement.matches(binding,mark)));
            if(identitiesMatch){
                new com.vncode.app.features.kiz.status.Kn3Repository().observe(shop,posting.postingNumber(),marks);
                new OzonAcceptanceKizReplacement().settle(shop,job,marks);
            }
            if(identitiesMatch&&marks.stream().anyMatch(m->m.state()==Kn3Mark.State.REJECTED)){
                var rejected=marks.stream().filter(m->m.state()==Kn3Mark.State.REJECTED).findFirst().orElseThrow();
                throw detailedRejection(shop,posting,job,marks,OzonKn3Protocol.replacement(posting.postingNumber(),raw,rejected,rejected.code()),rejected.fingerprint());
            }
            boolean same=marks.size()==bindings.size()&&bindings.stream().allMatch(binding->marks.stream().anyMatch(mark->
                    mark.productId().equals(binding.productId())&&mark.exemplarId().equals(binding.exemplarId())
                            &&mark.fingerprint().equals(Kn3Mark.fingerprint(binding.rawCode()))&&mark.state()==Kn3Mark.State.ACCEPTED));
            if(same){
                var status=OzonExemplarJson.status(raw,bindings.size());
                // Posting marks can pass after receipt without offering assembly again.
                boolean confirmedAfterReceipt="awaiting_deliver".equals(posting.status())
                        &&status.hasRemoteMarks()&&status.allMarksPassed()&&!status.rejected();
                if(status.accepted()||confirmedAfterReceipt){
                    if(job.stage()==OzonExemplarJobStage.SET_PENDING)job=jobs.transition(job,OzonExemplarJobStage.VERIFYING,job.requestFingerprint(),null,false);
                    if(job.stage()==OzonExemplarJobStage.VERIFYING||job.stage()==OzonExemplarJobStage.RECONCILE_REQUIRED)jobs.consumeAccepted(job,marks);
                    new OzonAcceptanceKizReplacement().settle(shop,job,marks);
                    jobs.logAction(shop.getId(),"accept_kiz",posting.postingNumber(),"reconciled",null,job.requestFingerprint());
                    return;
                }
            }
            if(attempt<7)try{Thread.sleep(250);}catch(InterruptedException stopped){Thread.currentThread().interrupt();throw new IOException("OZON_ACCEPT_KIZ_PENDING",stopped);}
        }
        throw new IOException("OZON_ACCEPT_KIZ_PENDING");
    }
    private void sendPreparedReplacement(Shop shop,OzonPostingDto posting,OzonApiClient api,OzonExemplarJob job,
            OzonAcceptanceKizReplacement.Ticket ticket,OzonAcceptanceKizReplacement replacements,KizSourceSelection sources)throws IOException {
        ListingIdentity.require(shop);LicenseRuntime.require(Permission.PACKING);
        // Existing imported/category bindings retain their GTIN-independent rule.
        // Any paid slot must still be the exact native variant before a new write.
        OzonPurchasedKizAssignment.requireCurrentPaidBindings(shop,posting,job,sources);
        var payload=ticket.payload();
        if(ticket.remoteRejected()){
            OzonKizProgress.report(OzonKizProgress.Stage.READ);
            var request=new JsonObject();request.addProperty("posting_number",posting.postingNumber());var fresh=api.exemplarStatus(request);
            var current=OzonKn3Protocol.parse(posting.postingNumber(),fresh);
            var target=current.stream().filter(m->m.state()==Kn3Mark.State.REJECTED&&m.fingerprint().equals(ticket.oldHash())).findFirst().orElseThrow(()->new IOException("OZON_ACCEPT_KIZ_EXISTING_MARKS"));
            var replacement=jobs.bindings(job.id()).stream().filter(b->b.productId().equals(target.productId())&&b.exemplarId().equals(target.exemplarId())
                    &&Kn3Mark.fingerprint(b.rawCode()).equals(ticket.newHash())).findFirst().orElseThrow(()->new IOException("OZON_ACCEPT_KIZ_EXISTING_MARKS"));
            payload=OzonKn3Protocol.replacement(posting.postingNumber(),fresh,target,replacement.rawCode());
            // Sibling mandatory marks must still be the exact owned bindings.
            var bound=jobs.bindings(job.id());
            if(current.size()!=bound.size()||current.stream().filter(m->m!=target).anyMatch(m->bound.stream().noneMatch(b->OzonAcceptanceKizReplacement.matches(b,m))))
                throw new IOException("OZON_ACCEPT_KIZ_EXISTING_MARKS");
        }else{
            OzonKizProgress.report(OzonKizProgress.Stage.READ);
            var remote=api.createOrGetExemplars(OzonExemplarService.createRequest(posting));
            var ids=OzonExemplarJson.exemplarIdsByProduct(remote);var bound=jobs.bindings(job.id());
            if(hasMarks(remote)||ids.values().stream().mapToInt(List::size).sum()!=bound.size()
                    ||bound.stream().anyMatch(b->!ids.getOrDefault(b.productId(),List.of()).contains(b.exemplarId())))
                throw new IOException("OZON_ACCEPT_KIZ_EXISTING_MARKS");
        }
        var sendingTicket=new OzonAcceptanceKizReplacement.Ticket(ticket.id(),ticket.state(),payload,ticket.oldHash(),ticket.newHash(),ticket.remoteRejected());
        var validationPayload=payload.deepCopy();
        for(var product:validationPayload.getAsJsonArray("products"))
            for(var exemplar:product.getAsJsonObject().getAsJsonArray("exemplars"))exemplar.getAsJsonObject().remove("exemplar_id");
        OzonPurchasedKizAssignment.requireCurrentPaidBindings(shop,posting,job,sources);
        OzonKizProgress.report(OzonKizProgress.Stage.VALIDATE);
        var raw=api.validateExemplars(validationPayload);var status=OzonExemplarJson.validation(raw,jobs.bindings(job.id()).size());
        if(status.rejected())throw detailedRejection(shop,posting,job,validationMarks(posting,raw,jobs.bindings(job.id())),payload,ticket.remoteRejected()?ticket.oldHash():"");
        if(!status.allMarksPassed())throw new IOException("OZON_ACCEPT_KIZ_PENDING");
        OzonPurchasedKizAssignment.requireCurrentPaidBindings(shop,posting,job,sources);
        jobs.requireCurrentBindingsBeforeSend(shop,posting.postingNumber(),job.id());
        String fingerprint=ListingIdentity.hash(payload.toString());
        if(!replacements.claim(shop,job,sendingTicket,fingerprint))throw new IOException("OZON_ACCEPT_KIZ_PENDING");
        try {
            ListingIdentity.require(shop);LicenseRuntime.require(Permission.PACKING);api.setExemplars(payload);
            replacements.state(shop,sendingTicket,"AWAITING");
            jobs.logAction(shop.getId(),"accept_kiz",posting.postingNumber(),"submitted",null,fingerprint);
            var current=jobs.find(shop.getId(),posting.postingNumber());
            if(current.stage()==OzonExemplarJobStage.SET_PENDING)jobs.transition(current,OzonExemplarJobStage.VERIFYING,fingerprint,null,false);
        }catch(OzonApiException failure){
            if(!failure.ambiguousMutation()){
                replacements.state(shop,sendingTicket,"FAILED");
                var current=jobs.find(shop.getId(),posting.postingNumber());
                if(current.stage()==OzonExemplarJobStage.SET_PENDING)jobs.transition(current,OzonExemplarJobStage.VALIDATED,fingerprint,failure.safeErrorCode(),false);
            }
            jobs.logAction(shop.getId(),"accept_kiz",posting.postingNumber(),failure.ambiguousMutation()?"ambiguous":"rejected",failure.safeErrorCode(),fingerprint);
            throw failure;
        }
    }
    private IOException detailedRejection(Shop shop,OzonPostingDto posting,OzonExemplarJob job,List<Kn3Mark> marks,JsonObject payload,String remoteAnchor){
        var generic=recordRejection(shop,posting,job);
        return marks.stream().anyMatch(m->m.state()==Kn3Mark.State.REJECTED)?new RejectedMarks(job,marks,payload,remoteAnchor):generic;
    }
    /** Validation has no exemplar IDs: resolve only a unique exact product/code pair, never array order. */
    private static List<Kn3Mark> validationMarks(OzonPostingDto posting,JsonObject raw,List<OzonExemplarJobRepository.KizBinding> bindings){
        var rejected=new HashSet<String>();var root=OzonKn3Protocol.result(raw);
        for(var product:OzonJson.array(root,"products")){
            if(!product.isJsonObject())continue;var p=product.getAsJsonObject();String id=OzonJson.text(p,"product_id");
            for(var exemplar:OzonJson.array(p,"exemplars")){
                if(!exemplar.isJsonObject())continue;
                for(var value:OzonJson.array(exemplar.getAsJsonObject(),"marks")){
                    if(!value.isJsonObject())continue;var mark=value.getAsJsonObject();
                    boolean invalid=mark.has("valid")&&mark.get("valid").isJsonPrimitive()
                            &&mark.getAsJsonPrimitive("valid").isBoolean()&&!mark.get("valid").getAsBoolean();
                    invalid|=!OzonJson.array(mark,"errors").isEmpty();
                    if(!invalid||!"mandatory_mark".equals(OzonJson.text(mark,"mark_type")))continue;
                    String hash=Kn3Mark.fingerprint(OzonJson.text(mark,"mark"));
                    var exact=bindings.stream().filter(b->b.productId().equals(id)&&Kn3Mark.fingerprint(b.rawCode()).equals(hash)).toList();
                    if(exact.size()==1)rejected.add(id+":"+exact.getFirst().exemplarId());
                }
            }
        }
        return bindings.stream().map(b->new Kn3Mark(posting.postingNumber(),b.productId(),b.exemplarId(),b.rawCode(),
                rejected.contains(b.productId()+":"+b.exemplarId())?Kn3Mark.State.REJECTED:Kn3Mark.State.PENDING,"VALIDATION_REJECTED")).toList();
    }
    private static final class RejectedMarks extends IOException {
        final OzonExemplarJob job;final List<Kn3Mark> marks;final JsonObject payload;final String remoteAnchor;
        RejectedMarks(OzonExemplarJob job,List<Kn3Mark> marks,JsonObject payload,String remoteAnchor){super("OZON_ACCEPT_KIZ_REJECTED");this.job=job;this.marks=List.copyOf(marks);this.payload=payload.deepCopy();this.remoteAnchor=remoteAnchor;}
    }
    private IOException recordRejection(Shop shop,OzonPostingDto posting,OzonExemplarJob job){
        jobs.logAction(shop.getId(),"accept_kiz",posting.postingNumber(),"rejected","OZON_ACCEPT_KIZ_REJECTED",job.requestFingerprint());
        // Keep the exact reservation for this order's combined label. Local printing does
        // not change the rejected accept_kiz action into a remote acceptance.
        jobs.transition(job,job.stage(),job.requestFingerprint(),"OZON_ACCEPT_KIZ_REJECTED",false);
        return new IOException("OZON_ACCEPT_KIZ_REJECTED");
    }
    private static boolean hasMarks(com.google.gson.JsonElement value) {
        if(value==null||value.isJsonNull())return false;
        if(value.isJsonObject())for(var entry:value.getAsJsonObject().entrySet()) {
            if((entry.getKey().equals("mark")||entry.getKey().equals("mandatory_mark"))&&entry.getValue().isJsonPrimitive()&&!entry.getValue().getAsString().isBlank())return true;
            if(hasMarks(entry.getValue()))return true;
        } else if(value.isJsonArray())for(var item:value.getAsJsonArray())if(hasMarks(item))return true;
        return false;
    }
}
