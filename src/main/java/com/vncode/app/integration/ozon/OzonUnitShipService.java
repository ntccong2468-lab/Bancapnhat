package com.vncode.app.integration.ozon;

import com.google.gson.*;
import com.vncode.app.features.license.LicenseModels.Permission;
import com.vncode.app.features.license.LicenseRuntime;
import com.vncode.app.integration.listing.ListingIdentity;
import com.vncode.app.integration.marketplace.MarketplaceGuard;
import com.vncode.app.models.Shop;
import com.vncode.app.features.kiz.KizSourceSelection;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.BiFunction;
import java.util.function.BooleanSupplier;
import java.util.function.IntConsumer;

/** One native v4 ship request, followed by authoritative per-child readback. */
final class OzonUnitShipService {
    private static final org.slf4j.Logger LOGGER=org.slf4j.LoggerFactory.getLogger(OzonUnitShipService.class);
    // Only independent, read-only child lookups overlap. The shared marketplace
    // HTTP budget and per-endpoint limiter still govern every request.
    private static final int CHILD_READ_AHEAD=2;
    private static final ThreadPoolExecutor CHILD_READERS=new ThreadPoolExecutor(2,2,30,TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(32),task->{var thread=new Thread(task,"vncode-ozon-child-read");thread.setDaemon(true);return thread;},
            new ThreadPoolExecutor.CallerRunsPolicy());
    private final OzonPostingRepository postings;
    private final OzonExemplarJobRepository jobs;
    private final BiFunction<Integer,OzonCredentials,OzonApiClient> clients;
    private final OzonUnitShipRepository receipts=new OzonUnitShipRepository();
    OzonUnitShipService(OzonPostingRepository postings,OzonExemplarJobRepository jobs,BiFunction<Integer,OzonCredentials,OzonApiClient> clients){this.postings=postings;this.jobs=jobs;this.clients=clients;}

    @FunctionalInterface interface ReadbackPause { void waitMillis(long millis) throws InterruptedException; }

    /** Settle the submitted batch together; never ship again or allocate another KIZ. */
    Map<String,OzonShipResult> settleSubmittedReadOnly(Shop shop,Collection<String> numbers,
            BooleanSupplier stopping,IntConsumer remaining,ReadbackPause pause)throws InterruptedException {
        MarketplaceGuard.requireOzon(shop);ListingIdentity.require(shop);
        if(numbers.size()>10000)throw new IllegalArgumentException("Too many shipment receipts");
        var pending=new LinkedHashSet<String>();
        for(String number:numbers){var receipt=receipts.find(shop,number);if(receipt!=null&&!receipt.state().equals("REJECTED"))pending.add(number);}
        var done=new LinkedHashMap<String,OzonShipResult>();
        var api=clients.apply(shop.getId(),new OzonCredentials(shop.getClientId(),shop.getApiKey()));
        for(int round=0;round<3&&!pending.isEmpty();round++){
            if(stopping.getAsBoolean()||Thread.currentThread().isInterrupted())break;
            // One delay per batch, never per posting. Later requests can settle while
            // the remaining independent orders are being accepted by Ozon.
            long delay=1000L<<round;
            for(long waited=0;waited<delay&&!stopping.getAsBoolean();waited+=250)pause.waitMillis(250);
            var pass=List.copyOf(pending);
            for(int offset=0;offset<pass.size()&&!stopping.getAsBoolean();offset+=CHILD_READ_AHEAD){
                ListingIdentity.require(shop);
                var futures=new LinkedHashMap<String,Future<OzonShipResult>>();
                try{
                    for(String number:pass.subList(offset,Math.min(pass.size(),offset+CHILD_READ_AHEAD))){
                        futures.put(number,CHILD_READERS.submit(()->{
                            if(stopping.getAsBoolean()||Thread.currentThread().isInterrupted())return null;
                            ListingIdentity.require(shop);
                            var receipt=receipts.find(shop,number);
                            if(receipt==null||receipt.state().equals("REJECTED"))return null;
                            // Unlike finishMarkedSplit, reconcile performs reads only.
                            return reconcile(shop,api,receipt,true);
                        }));
                    }
                    for(var entry:futures.entrySet())try{
                        var result=entry.getValue().get();
                        if(result!=null){done.put(entry.getKey(),result);pending.remove(entry.getKey());}
                    }catch(ExecutionException unresolved){
                        var cause=unresolved.getCause();
                        if(cause instanceof SecurityException changed)throw changed;
                        if(cause instanceof com.vncode.app.features.license.LicenseGate.LicenseDeniedException denied)throw denied;
                        if(!(cause instanceof IOException))throw new IllegalStateException("OZON_READBACK_FAILED",cause);
                        // The durable receipt and the ordinary sync worker retain any
                        // unresolved outcome; this method cannot convert it to success.
                    }
                }finally{futures.values().forEach(future->{if(!future.isDone())future.cancel(true);});}
                remaining.accept(pending.size());
            }
        }
        return java.util.Collections.unmodifiableMap(done);
    }

    OzonShipResult ship(Shop shop,String number,boolean confirmed)throws IOException {
        return ship(shop,number,confirmed,null);
    }
    OzonShipResult ship(Shop shop,String number,boolean confirmed,KizSourceSelection sources)throws IOException {
        return ship(shop,number,confirmed,sources,false);
    }

    OzonShipResult ship(Shop shop,String number,boolean confirmed,KizSourceSelection sources,
                        boolean deferOptional)throws IOException {
        MarketplaceGuard.requireOzon(shop);if(!confirmed)throw new IllegalArgumentException("Explicit confirmation is required before accepting Ozon postings.");
        ListingIdentity.require(shop);number=OzonApiClient.requireExternalId(number,"posting number");
        var receipt=receipts.find(shop,number);
        // A still-pending parent owns all of its children and the original
        // source snapshot. Do not create a competing child shipment intent.
        if(receipt==null&&receipts.pendingParentOfChild(shop,number)!=null)
            throw new OzonApiException("reconcile_required",0,false,true,null);
        var api=clients.apply(shop.getId(),new OzonCredentials(shop.getClientId(),shop.getApiKey()));
        if(receipt!=null&&!receipt.state().equals("REJECTED"))return splitOnly(receipt)?finishMarkedSplit(shop,api,receipt,deferOptional):reconcile(shop,api,receipt,true);
        LicenseRuntime.require(Permission.PACKING);
        var raw=api.getPosting(number,true,true);
        var source=OzonJson.requirePostingDetail(raw,number).withTrackingOwner(api.syncOwnerFingerprint(shop.getId()));
        // A missing field in the API response is unknown, not proof that the
        // product is exempt from marking. Verify fresh data before any ship.
        var nested=OzonJson.object(raw,"result");var detail=nested.isEmpty()?raw:nested;
        if(!detail.has("requirements")||!detail.get("requirements").isJsonObject())
            throw new IOException("OZON_ACCEPT_KIZ_REQUIREMENTS_UNVERIFIED");
        var requirements=detail.getAsJsonObject("requirements");
        var mandatory=requirements.get("products_requiring_mandatory_mark");
        var optional=OzonJson.object(detail,"optional").get("products_with_possible_mandatory_mark");
        if(optional==null)optional=requirements.get("products_requiring_optional_mark");
        if(!validMarkIds(mandatory))
            throw new IOException("OZON_ACCEPT_KIZ_REQUIREMENTS_UNVERIFIED");
        var oldMarkJob=deferOptional?jobs.find(shop.getId(),number):null;
        boolean alreadyMarking=deferOptional&&(jobs.latestActionStatus(shop.getId(),"accept_kiz",number)!=null
                ||oldMarkJob!=null&&oldMarkJob.mutationAttemptedAt()!=null&&!oldMarkJob.mutationAttemptedAt().isBlank());
        if(!deferOptional||alreadyMarking){
            if(optional==null||!optional.isJsonArray()) {
                var mandatoryIds=new HashSet<>(OzonJson.strings(mandatory));
                if(source.items().stream().anyMatch(item->!mandatoryIds.contains(item.productId())))
                    throw new IOException("OZON_ACCEPT_KIZ_REQUIREMENTS_UNVERIFIED");
            } else if(!validMarkIds(optional))throw new IOException("OZON_ACCEPT_KIZ_REQUIREMENTS_UNVERIFIED");
        }
        // A split response can be lost before children are recorded. If this
        // posting shares the unfinished parent order/warehouse, keep it pending
        // until the original split is reconciled instead of allocating anew.
        if(receipts.pendingParentForPosting(shop,source)!=null)
            throw new OzonApiException("reconcile_required",0,false,true,null);
        if((!deferOptional||alreadyMarking||OzonRequirementGuard.requiresShippingKiz(source))
                &&OzonAcceptanceKizService.requiredBeforeAccept(shop,source,sources)) {
            if(OzonPackageBuilder.unitCount(source)>1)return startMarkedSplit(shop,api,source,raw,sources,deferOptional);
            source=new OzonAcceptanceKizService(jobs).prepareForReceipt(shop,source,api,sources,deferOptional);
        }
        if(!source.canShip()||!"awaiting_packaging".equals(source.status()))throw new IllegalStateException("OZON_SPLIT_NOT_SHIPPABLE");
        if(source.orderId().isBlank()||source.warehouseId().isBlank())throw new IllegalStateException("OZON_SPLIT_MISSING_IDENTITY");
        int units=OzonPackageBuilder.unitCount(source);
        if(units>1&&containsMarks(OzonJson.object(raw,"result")))throw new IllegalStateException("OZON_SPLIT_HAS_BOUND_KIZ");
        var request=OzonPackageBuilder.perUnitPackages(source);String fingerprint=hash(request.toString());
        if(!receipts.begin(shop,source,request.toString(),fingerprint,units,sources))return reconcile(shop,api,receipts.find(shop,number),true);
        jobs.logAction(shop.getId(),"ship_units",number,"pending",null,fingerprint);
        try {
            ListingIdentity.require(shop);LicenseRuntime.require(Permission.PACKING);
            var response=api.ship(request);
            var children=responseChildren(response,units);
            receipts.update(shop,number,"ACCEPTED",children);
            jobs.logAction(shop.getId(),"ship_units",number,"accepted",null,fingerprint);
        }catch(OzonApiException rejected){
            if(!rejected.ambiguousMutation()){
                receipts.update(shop,number,"REJECTED",null);jobs.logAction(shop.getId(),"ship_units",number,"rejected",rejected.safeErrorCode(),fingerprint);throw rejected;
            }
            receipts.update(shop,number,"AMBIGUOUS",null);
        }catch(com.vncode.app.features.license.LicenseGate.LicenseDeniedException denied){receipts.update(shop,number,"REJECTED",null);throw denied;
        }catch(IOException malformed){receipts.update(shop,number,"AMBIGUOUS",null);}
        return reconcile(shop,api,receipts.find(shop,number),false);
    }

    private static boolean splitOnly(OzonUnitShipRepository.Receipt receipt) {
        return JsonParser.parseString(receipt.request()).getAsJsonObject().has("postings");
    }
    private OzonShipResult startMarkedSplit(Shop shop,OzonApiClient api,OzonPostingDto source,JsonObject raw,KizSourceSelection sources,boolean deferOptional)throws IOException {
        if(!"awaiting_packaging".equals(source.status()))throw new IllegalStateException("OZON_SPLIT_NOT_SHIPPABLE");
        if(source.orderId().isBlank()||source.warehouseId().isBlank())throw new IllegalStateException("OZON_SPLIT_MISSING_IDENTITY");
        if(containsMarks(OzonJson.object(raw,"result")))throw new IllegalStateException("OZON_SPLIT_HAS_BOUND_KIZ");
        var packages=OzonPackageBuilder.perUnitPackages(source);var request=new JsonObject();
        request.addProperty("posting_number",source.postingNumber());request.add("postings",packages.get("packages"));
        int units=OzonPackageBuilder.unitCount(source);String fingerprint=hash(request.toString());
        if(receipts.begin(shop,source,request.toString(),fingerprint,units,sources)) {
            try {
                ListingIdentity.require(shop);LicenseRuntime.require(Permission.PACKING);
                var response=api.splitWithoutAssembly(request);var children=new LinkedHashSet<String>();
                var parent=response.get("parent_posting");
                if(parent!=null&&parent.isJsonObject()&&!OzonJson.array(parent.getAsJsonObject(),"products").isEmpty())children.add(OzonJson.text(parent.getAsJsonObject(),"posting_number"));
                for(var child:OzonJson.array(response,"postings")) {
                    if(!child.isJsonObject())throw pending("OZON_SPLIT_READBACK_REQUIRED",null);
                    children.add(OzonJson.text(child.getAsJsonObject(),"posting_number"));
                }
                if(children.size()!=units||children.stream().anyMatch(String::isBlank))throw pending("OZON_SPLIT_READBACK_REQUIRED",null);
                receipts.update(shop,source.postingNumber(),"ACCEPTED",List.copyOf(children));
            } catch(OzonApiException failure) {
                receipts.update(shop,source.postingNumber(),failure.ambiguousMutation()?"AMBIGUOUS":"REJECTED",null);throw failure;
            } catch(com.vncode.app.features.license.LicenseGate.LicenseDeniedException denied) {
                receipts.update(shop,source.postingNumber(),"REJECTED",null);throw denied;
            } catch(IOException failure) {receipts.update(shop,source.postingNumber(),"AMBIGUOUS",null);throw failure;}
        }
        return finishMarkedSplit(shop,api,receipts.find(shop,source.postingNumber()),deferOptional);
    }
    private OzonShipResult finishMarkedSplit(Shop shop,OzonApiClient api,OzonUnitShipRepository.Receipt receipt,boolean deferOptional)throws IOException {
        var source=receipt.source();int expected=OzonPackageBuilder.unitCount(source);var numbers=new LinkedHashSet<>(receipt.children());
        if(numbers.size()!=expected) {
            var raw=api.getPosting(source.postingNumber(),true,true);var parent=OzonJson.requirePostingDetail(raw,source.postingNumber()).withTrackingOwner(api.syncOwnerFingerprint(shop.getId()));
            if(!parent.orderId().equals(source.orderId()))throw pending("OZON_SPLIT_FOREIGN_CHILD",null);
            for(var value:OzonJson.array(OzonJson.object(OzonJson.object(raw,"result"),"related_postings"),"related_posting_numbers"))numbers.add(childNumber(value));
            if(OzonPackageBuilder.unitCount(parent)==1)numbers.add(parent.postingNumber());
            if(numbers.size()!=expected)throw pending("OZON_SPLIT_READBACK_REQUIRED",null);
            receipts.update(shop,source.postingNumber(),"ACCEPTED",List.copyOf(numbers));
        }
        var children=new LinkedHashMap<String,OzonPostingDto>();var actual=new TreeMap<String,Integer>();
        for(var child:readSplitChildren(shop,api,List.copyOf(numbers))) {
            var number=child.postingNumber();
            if(!source.orderId().equals(child.orderId())||!source.warehouseId().equals(child.warehouseId())||OzonPackageBuilder.unitCount(child)!=1)throw pending("OZON_SPLIT_FOREIGN_CHILD",null);
            for(var item:child.items())actual.merge(sku(item),item.quantity(),Math::addExact);children.put(number,child);
        }
        if(!quantities(source).equals(actual))throw pending("OZON_SPLIT_QUANTITY_MISMATCH",null);
        // Conserve every unit before assigning marks or assembling any child. Restart resumes native IDs.
        var shipper=new OzonShipService(postings,new OzonProductGtinMappingRepository(),jobs,clients);
        // The source was frozen before the original split. On restart, never
        // silently use the seller's new selection for an existing transaction.
        IOException firstFailure=null;
        for(var child:children.values())if("awaiting_packaging".equals(child.status()))try{
            shipper.ship(shop,child.postingNumber(),true,receipt.sources(),deferOptional);
        }catch(IOException failure){
            if(Thread.currentThread().isInterrupted()||failure instanceof OzonApiException apiError
                    &&Set.of(401,403,429).contains(apiError.statusCode()))throw failure;
            // One rejected child does not prevent other independent children from being accepted.
            if(firstFailure==null)firstFailure=failure;else firstFailure.addSuppressed(failure);
        }
        if(firstFailure!=null)throw firstFailure;
        return reconcile(shop,api,receipts.find(shop,source.postingNumber()),false);
    }

    private static List<OzonPostingDto> readSplitChildren(Shop shop,OzonApiClient api,List<String> numbers)throws IOException {
        var result=new ArrayList<OzonPostingDto>(numbers.size());
        for(int offset=0;offset<numbers.size();offset+=CHILD_READ_AHEAD) {
            if(Thread.currentThread().isInterrupted())throw pending("OZON_SPLIT_READBACK_REQUIRED",null);
            var window=numbers.subList(offset,Math.min(offset+CHILD_READ_AHEAD,numbers.size()));
            var reads=new ArrayList<Future<OzonPostingDto>>(window.size());
            try {
                for(String number:window)reads.add(CHILD_READERS.submit(()->{
                    ListingIdentity.require(shop);
                    return OzonJson.requirePostingDetail(api.getPosting(number,true,true),number).withTrackingOwner(api.syncOwnerFingerprint(shop.getId()));
                }));
                for(var read:reads)try {result.add(read.get());}
                catch(InterruptedException stopped){Thread.currentThread().interrupt();throw pending("OZON_SPLIT_READBACK_REQUIRED",stopped);}
                catch(ExecutionException failed){
                    Throwable cause=failed.getCause();
                    if(cause instanceof IOException io)throw io;
                    if(cause instanceof RuntimeException runtime)throw runtime;
                    throw pending("OZON_SPLIT_READBACK_REQUIRED",cause);
                }
            } finally {for(var read:reads)if(!read.isDone())read.cancel(true);}
        }
        return List.copyOf(result);
    }

    private OzonShipResult reconcile(Shop shop,OzonApiClient api,OzonUnitShipRepository.Receipt receipt,boolean resumed)throws IOException {
        if(receipt==null)throw pending("OZON_SPLIT_READBACK_REQUIRED",null);
        var source=receipt.source();int expected=OzonPackageBuilder.unitCount(source);
        var numbers=new LinkedHashSet<>(receipt.children());
        var fresh=new LinkedHashMap<String,OzonPostingDto>();
        try{
            if(numbers.size()!=expected){
                var raw=api.getPosting(source.postingNumber(),true,true);
                var parent=OzonJson.requirePostingDetail(raw,source.postingNumber()).withTrackingOwner(api.syncOwnerFingerprint(shop.getId()));
                if(!parent.orderId().equals(source.orderId()))throw pending("OZON_SPLIT_FOREIGN_CHILD",null);
                var related=OzonJson.object(OzonJson.object(raw,"result"),"related_postings").get("related_posting_numbers");
                if(related!=null){
                    if(!related.isJsonArray()||related.getAsJsonArray().size()>OzonPackageBuilder.MAX_UNIT_PACKAGES)throw pending("OZON_SPLIT_READBACK_REQUIRED",null);
                    for(var value:related.getAsJsonArray())numbers.add(childNumber(value));
                }
                if(OzonPackageBuilder.unitCount(parent)==1){numbers.add(parent.postingNumber());fresh.put(parent.postingNumber(),parent);}
                if(numbers.size()!=expected)throw pending("OZON_SPLIT_READBACK_REQUIRED",null);
                receipts.update(shop,source.postingNumber(),"ACCEPTED",List.copyOf(numbers));
            }
            var actual=new LinkedHashMap<String,Integer>();
            for(String child:numbers){
                ListingIdentity.require(shop);
                var posting=fresh.get(child);
                if(posting==null)posting=OzonJson.requirePostingDetail(api.getPosting(child,true,true),child).withTrackingOwner(api.syncOwnerFingerprint(shop.getId()));
                if(!source.orderId().equals(posting.orderId())||!source.warehouseId().equals(posting.warehouseId())||OzonPackageBuilder.unitCount(posting)!=1)throw pending("OZON_SPLIT_FOREIGN_CHILD",null);
                if("ship_failed".equals(posting.substatus()))throw pending("OZON_SPLIT_SHIP_FAILED",null);
                if(!Set.of("awaiting_deliver","delivering","delivered").contains(posting.status()))throw pending("OZON_SPLIT_READBACK_REQUIRED",null);
                for(var item:posting.items())actual.merge(sku(item),item.quantity(),Math::addExact);
                fresh.put(child,posting);
            }
            if(!quantities(source).equals(actual))throw pending("OZON_SPLIT_QUANTITY_MISMATCH",null);
            // Actual children only; their native IDs feed the existing label and KIZ flow.
            receipts.complete(shop,source.postingNumber(),List.copyOf(fresh.values()));
            jobs.logAction(shop.getId(),"ship_units",source.postingNumber(),"reconciled",null,receipt.fingerprint());
            return new OzonShipResult(source.postingNumber(),"awaiting_deliver",resumed,List.copyOf(numbers));
        }catch(OzonApiException error){if(error.ambiguousMutation())throw error;throw pending("OZON_SPLIT_READBACK_REQUIRED",error);
        }catch(IOException|RuntimeException error){throw pending("OZON_SPLIT_READBACK_REQUIRED",error);}
    }

    /** At most three GETs per ordinary turn. Never calls ship or allocates/reassigns KIZ. */
    int reconcilePendingReadOnly(Shop shop,OzonApiClient api,int maximumReads){
        MarketplaceGuard.requireOzon(shop);ListingIdentity.require(shop);
        if(maximumReads<1||maximumReads>3)throw new IllegalArgumentException("Readback budget must be between 1 and 3");
        int completed=0,remaining=maximumReads;
        for(var receipt:receipts.pending(shop)){
            var source=receipt.source();var numbers=new LinkedHashSet<>(receipt.children());
            var readbacks=new LinkedHashMap<>(receipt.readbacks());int next=receipt.nextChild();
            try{
                int expected=OzonPackageBuilder.unitCount(source);
                if(numbers.size()!=expected){
                    remaining--;
                    var raw=api.getPosting(source.postingNumber(),true,true);
                    var parent=OzonJson.requirePostingDetail(raw,source.postingNumber()).withTrackingOwner(api.syncOwnerFingerprint(shop.getId()));
                    if(!source.orderId().equals(parent.orderId()))throw pending("OZON_SPLIT_FOREIGN_CHILD",null);
                    var related=OzonJson.object(OzonJson.object(raw,"result"),"related_postings").get("related_posting_numbers");
                    if(related!=null){
                        if(!related.isJsonArray()||related.getAsJsonArray().size()>OzonPackageBuilder.MAX_UNIT_PACKAGES)throw pending("OZON_SPLIT_READBACK_REQUIRED",null);
                        for(var value:related.getAsJsonArray())numbers.add(childNumber(value));
                    }
                    if(OzonPackageBuilder.unitCount(parent)==1){numbers.add(parent.postingNumber());if(validReadyChild(source,parent))readbacks.put(parent.postingNumber(),parent);}
                    if(numbers.size()!=expected)throw pending("OZON_SPLIT_READBACK_REQUIRED",null);
                    receipts.update(shop,source.postingNumber(),"ACCEPTED",List.copyOf(numbers));
                }
                var ordered=List.copyOf(numbers);int visited=0;
                while(remaining>0&&visited<ordered.size()){
                    String number=ordered.get(Math.floorMod(next,ordered.size()));next=Math.floorMod(next+1,ordered.size());visited++;
                    if(readbacks.containsKey(number))continue;
                    remaining--;ListingIdentity.require(shop);
                    var child=OzonJson.requirePostingDetail(api.getPosting(number,true,true),number).withTrackingOwner(api.syncOwnerFingerprint(shop.getId()));
                    if(validReadyChild(source,child))readbacks.put(number,child);
                }
                if(readbacks.keySet().equals(numbers)){
                    var actual=new TreeMap<String,Integer>();for(var child:readbacks.values())for(var item:child.items())actual.merge(sku(item),item.quantity(),Math::addExact);
                    if(!quantities(source).equals(actual)){
                        // A complete but inconsistent snapshot must be read again:
                        // retaining it would skip every GET forever after Ozon
                        // corrects its asynchronous child data.
                        readbacks.clear();
                        throw pending("OZON_SPLIT_QUANTITY_MISMATCH",null);
                    }
                    receipts.complete(shop,source.postingNumber(),ordered.stream().map(readbacks::get).toList());
                    jobs.logAction(shop.getId(),"ship_units",source.postingNumber(),"reconciled",null,receipt.fingerprint());completed++;
                }
            }catch(IOException|RuntimeException waiting){
                String code=waiting instanceof OzonApiException error?error.safeErrorCode():"OZON_SPLIT_READBACK_REQUIRED";
                LOGGER.warn("Ozon unit shipment readback remains pending: {}",code);
            }finally{
                // Advance even on bad/foreign data. The independent normal FBS status
                // batch still runs after this bounded read-only reconciliation turn.
                receipts.readbackProgress(shop,source.postingNumber(),readbacks,next);
            }
            if(remaining<=0)break;
        }return completed;
    }
    private static boolean validReadyChild(OzonPostingDto source,OzonPostingDto child)throws IOException {
        if(!source.orderId().equals(child.orderId())||!source.warehouseId().equals(child.warehouseId())||OzonPackageBuilder.unitCount(child)!=1)throw pending("OZON_SPLIT_FOREIGN_CHILD",null);
        if("ship_failed".equals(child.substatus()))throw pending("OZON_SPLIT_SHIP_FAILED",null);
        return Set.of("awaiting_deliver","delivering","delivered").contains(child.status());
    }
    private static List<String> responseChildren(JsonObject response,int expected)throws IOException {
        var result=response.get("result");if(result==null||!result.isJsonArray()||result.getAsJsonArray().isEmpty()||result.getAsJsonArray().size()>expected)throw pending("OZON_SPLIT_READBACK_REQUIRED",null);
        var numbers=new LinkedHashSet<String>();for(var value:result.getAsJsonArray())if(!numbers.add(childNumber(value)))throw pending("OZON_SPLIT_READBACK_REQUIRED",null);
        return List.copyOf(numbers);
    }
    private static String childNumber(JsonElement value)throws IOException {
        if(value==null||!value.isJsonPrimitive()||!value.getAsJsonPrimitive().isString())throw pending("OZON_SPLIT_READBACK_REQUIRED",null);
        try{return OzonApiClient.requireExternalId(value.getAsString(),"child posting");}catch(RuntimeException invalid){throw pending("OZON_SPLIT_READBACK_REQUIRED",invalid);}
    }
    private static Map<String,Integer> quantities(OzonPostingDto posting){var quantities=new TreeMap<String,Integer>();for(var item:posting.items())quantities.merge(sku(item),item.quantity(),Math::addExact);return quantities;}
    private static String sku(OzonPostingItemDto item){return Long.toString(Long.parseLong(item.sku().isBlank()?item.productId():item.sku()));}
    private static boolean containsMarks(JsonElement value){
        if(value==null||value.isJsonNull())return false;
        if(value.isJsonArray()){for(var item:value.getAsJsonArray())if(containsMarks(item))return true;}
        if(value.isJsonObject())for(var entry:value.getAsJsonObject().entrySet()){
            if(entry.getKey().equals("marks")&&!entry.getValue().isJsonNull()&&!entry.getValue().isJsonArray())throw new IllegalStateException("OZON_SPLIT_MARK_DATA_INVALID");
            if(Set.of("mandatory_mark","mark").contains(entry.getKey())&&hasCode(entry.getValue()))return true;
            if(containsMarks(entry.getValue()))return true;
        }return false;
    }
    private static boolean hasCode(JsonElement value){
        if(value==null||value.isJsonNull())return false;
        if(value.isJsonPrimitive()){
            if(!value.getAsJsonPrimitive().isString())throw new IllegalStateException("OZON_SPLIT_MARK_DATA_INVALID");
            return !value.getAsString().isBlank();
        }
        if(value.isJsonArray())for(var code:value.getAsJsonArray())if(hasCode(code))return true;
        if(value.isJsonObject())throw new IllegalStateException("OZON_SPLIT_MARK_DATA_INVALID");return false;
    }
    static boolean validMarkIds(JsonElement value) {
        if(value==null||!value.isJsonArray())return false;
        for(var item:value.getAsJsonArray()) {
            if(item==null||!item.isJsonPrimitive()||item.getAsJsonPrimitive().isBoolean())return false;
            String id=item.getAsString();
            if(!id.matches("[1-9][0-9]{0,18}"))return false;
            try { if(Long.parseLong(id)<=0)return false; } catch(NumberFormatException invalid){return false;}
        }
        return true;
    }
    private static OzonApiException pending(String code,Throwable cause){return new OzonApiException("reconcile_required",0,false,true,cause,null,code);}
    private static String hash(String value){try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));}catch(java.security.NoSuchAlgorithmException impossible){throw new IllegalStateException(impossible);}}
}
