package com.example.meowmba.core.billing

import android.app.Activity
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Base64
import com.android.billingclient.api.AcknowledgePurchaseParams
import com.android.billingclient.api.BillingClient
import com.android.billingclient.api.BillingClientStateListener
import com.android.billingclient.api.BillingFlowParams
import com.android.billingclient.api.BillingResult
import com.android.billingclient.api.PendingPurchasesParams
import com.android.billingclient.api.ProductDetails
import com.android.billingclient.api.Purchase
import com.android.billingclient.api.QueryProductDetailsParams
import com.android.billingclient.api.QueryPurchasesParams
import com.example.meowmba.BuildConfig
import java.security.KeyFactory
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject

enum class FacePack(val productId: String, val title: String) {
    Robots("meow_robot_faces", "Robot Faces"),
    Spirits("meow_spirit_faces", "Spirit Faces"),
}

object FacePackAccess {
    private val licenseKey by lazy {
        runCatching {
            KeyFactory.getInstance("RSA").generatePublic(
                X509EncodedKeySpec(Base64.decode(BuildConfig.FACE_PACK_PLAY_KEY, Base64.DEFAULT)),
            )
        }.getOrNull()
    }

    val configured: Boolean get() = licenseKey != null

    private fun prefs(context: Context) = context.getSharedPreferences("meow_face_pack_receipts", Context.MODE_PRIVATE)

    fun owns(context: Context, pack: FacePack): Boolean {
        val row = prefs(context).getString(pack.productId, null) ?: return false
        return runCatching {
            val receipt = JSONObject(row)
            pack in verify(context, Purchase(receipt.getString("data"), receipt.getString("signature")))
        }.getOrDefault(false)
    }

    internal fun verify(context: Context, purchase: Purchase): Set<FacePack> {
        val key = licenseKey ?: return emptySet()
        if (purchase.packageName != context.packageName || purchase.purchaseToken.isBlank() ||
            purchase.purchaseState != Purchase.PurchaseState.PURCHASED) return emptySet()
        val signed = runCatching {
            Signature.getInstance("SHA1withRSA").run {
                initVerify(key)
                update(purchase.originalJson.toByteArray(Charsets.UTF_8))
                verify(Base64.decode(purchase.signature, Base64.DEFAULT))
            }
        }.getOrDefault(false)
        return if (signed) FacePack.entries.filterTo(mutableSetOf()) { it.productId in purchase.products } else emptySet()
    }

    internal fun grant(context: Context, purchase: Purchase, packs: Set<FacePack>) {
        val receipt = JSONObject().put("data", purchase.originalJson).put("signature", purchase.signature).toString()
        prefs(context).edit().apply {
            packs.forEach { putString(it.productId, receipt) }
        }.apply()
    }

    internal fun reconcile(context: Context, current: Set<FacePack>) {
        prefs(context).edit().apply {
            FacePack.entries.filterNot { it in current }.forEach { remove(it.productId) }
        }.apply()
    }
}

internal class FacePackStore(context: Context) {
    private val app = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private var closed = false
    private var revision = 0
    private var client: BillingClient? = null
    private val offers = mutableMapOf<FacePack, Pair<ProductDetails, ProductDetails.OneTimePurchaseOfferDetails>>()
    private val acknowledging = mutableSetOf<String>()
    private fun owned() = FacePack.entries.filterTo(mutableSetOf()) { FacePackAccess.owns(app, it) }
    private val mutableState = MutableStateFlow(State(owned = owned()))
    val state = mutableState.asStateFlow()

    data class State(val prices: Map<FacePack, String> = emptyMap(), val owned: Set<FacePack> = emptySet(),
                     val message: String? = null)

    private fun onMain(action: () -> Unit) {
        main.post { if (!closed) action() }
    }

    fun connect() {
        if (!FacePackAccess.configured || client != null) return
        val billing = BillingClient.newBuilder(app)
            .setListener { result, purchases ->
                onMain {
                    when (result.responseCode) {
                        BillingClient.BillingResponseCode.OK -> {
                            revision++
                            accept(purchases.orEmpty())
                        }
                        BillingClient.BillingResponseCode.ITEM_ALREADY_OWNED -> restore()
                        BillingClient.BillingResponseCode.USER_CANCELED -> Unit
                        else -> message("Google Play could not complete the purchase.")
                    }
                }
            }
            .enablePendingPurchases(PendingPurchasesParams.newBuilder().enableOneTimeProducts().build())
            .enableAutoServiceReconnection()
            .build()
        client = billing
        billing.startConnection(object : BillingClientStateListener {
            override fun onBillingServiceDisconnected() = Unit
            override fun onBillingSetupFinished(result: BillingResult) {
                onMain {
                    if (result.responseCode == BillingClient.BillingResponseCode.OK) {
                        loadOffers(billing)
                        restore()
                    } else message("The Google Play store is unavailable.")
                }
            }
        })
    }

    private fun loadOffers(billing: BillingClient) {
        val query = QueryProductDetailsParams.newBuilder().setProductList(FacePack.entries.map {
            QueryProductDetailsParams.Product.newBuilder().setProductId(it.productId)
                .setProductType(BillingClient.ProductType.INAPP).build()
        }).build()
        billing.queryProductDetailsAsync(query) { result, products ->
            onMain {
                if (result.responseCode != BillingClient.BillingResponseCode.OK) {
                    message("Prices could not be loaded from Google Play.")
                    return@onMain
                }
                offers.clear()
                products.productDetailsList.forEach { product ->
                    val pack = FacePack.entries.firstOrNull { it.productId == product.productId }
                    val offer = product.oneTimePurchaseOfferDetailsList?.firstOrNull()
                    if (pack != null && offer?.offerToken != null) offers[pack] = product to offer
                }
                mutableState.value = mutableState.value.copy(prices = offers.mapValues { it.value.second.formattedPrice })
            }
        }
    }

    fun buy(activity: Activity, pack: FacePack) {
        val billing = client ?: return
        val (product, offer) = offers[pack] ?: return
        val token = offer.offerToken ?: return
        val productParams = BillingFlowParams.ProductDetailsParams.newBuilder()
            .setProductDetails(product).setOfferToken(token).build()
        val result = billing.launchBillingFlow(activity, BillingFlowParams.newBuilder()
            .setProductDetailsParamsList(listOf(productParams)).build())
        when (result.responseCode) {
            BillingClient.BillingResponseCode.OK -> message(null)
            BillingClient.BillingResponseCode.ITEM_ALREADY_OWNED -> restore()
            else -> message("Google Play could not open checkout.")
        }
    }

    fun restore() {
        val billing = client ?: run { connect(); return }
        if (!billing.isReady) return
        val requested = ++revision
        val query = QueryPurchasesParams.newBuilder().setProductType(BillingClient.ProductType.INAPP).build()
        billing.queryPurchasesAsync(query) { result, purchases ->
            onMain {
                if (revision != requested) return@onMain
                if (result.responseCode == BillingClient.BillingResponseCode.OK) {
                    FacePackAccess.reconcile(app, purchases.flatMap { FacePackAccess.verify(app, it) }.toSet())
                    accept(purchases)
                } else message("Purchases could not be restored from Google Play.")
            }
        }
    }

    private fun accept(purchases: List<Purchase>) {
        var pending = false
        var invalid = false
        for (purchase in purchases) {
            if (FacePack.entries.none { it.productId in purchase.products }) continue
            if (purchase.purchaseState == Purchase.PurchaseState.PENDING) {
                pending = true
                continue
            }
            val packs = FacePackAccess.verify(app, purchase)
            if (packs.isEmpty()) invalid = true
            else if (purchase.isAcknowledged) FacePackAccess.grant(app, purchase, packs)
            else acknowledge(purchase, packs)
        }
        mutableState.value = mutableState.value.copy(owned = owned())
        when {
            invalid -> message("Google Play returned a receipt Meow could not verify.")
            pending -> message("Payment is pending in Google Play.")
        }
    }

    private fun acknowledge(purchase: Purchase, packs: Set<FacePack>) {
        val billing = client ?: return
        if (!acknowledging.add(purchase.purchaseToken)) return
        val params = AcknowledgePurchaseParams.newBuilder().setPurchaseToken(purchase.purchaseToken).build()
        billing.acknowledgePurchase(params) { result ->
            onMain {
                acknowledging.remove(purchase.purchaseToken)
                if (result.responseCode == BillingClient.BillingResponseCode.OK) {
                    FacePackAccess.grant(app, purchase, packs)
                    mutableState.value = mutableState.value.copy(owned = owned(), message = null)
                } else message("Restore purchases to finish unlocking this pack.")
            }
        }
    }

    private fun message(text: String?) { mutableState.value = mutableState.value.copy(message = text) }

    fun close() {
        closed = true
        client?.endConnection()
        client = null
    }
}
