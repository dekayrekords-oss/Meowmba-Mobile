plugins { id("com.android.ai-pack") }
aiPack {
    packName = "basic_chat_pack"
    dynamicDelivery { deliveryType = "install-time" }
}
