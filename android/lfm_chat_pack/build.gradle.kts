plugins { id("com.android.ai-pack") }
aiPack {
    packName = "lfm_chat_pack"
    dynamicDelivery { deliveryType = "install-time" }
}
