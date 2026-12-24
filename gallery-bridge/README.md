# Gallery Bridge

แอป Android ที่ให้ Claude ช่วยดูและจัดระเบียบแกลเลอรีในมือถือ โดย Claude ทำได้แค่**เสนอแผน** รูปจะย้ายก็ต่อเมื่อคุณกดอนุมัติในแอป และย้ายกลับได้

```
Claude ──HTTPS──▶ relay (Cloudflare Worker ของคุณ) ◀──WebSocket── แอปบนมือถือ ── แกลเลอรี
```

มือถือเป็นฝ่ายเชื่อมออกไปหา relay จึงไม่ต้องเปิดพอร์ตหรือมี IP จริง

## ติดตั้ง

ต้องใช้ Android 11 ขึ้นไป บัญชี Cloudflare และบัญชี GitHub

1. **ติดตั้ง relay** กดปุ่มนี้แล้วทำตามหน้าจอ Cloudflare จะได้ที่อยู่แบบ `gallery-bridge-relay.ชื่อคุณ.workers.dev` (ปุ่มใช้ได้เมื่อโค้ดอยู่บน `main` แล้ว)

   [![Deploy to Cloudflare](https://deploy.workers.cloudflare.com/button)](https://deploy.workers.cloudflare.com/?url=https://github.com/PhatthadonA/PhatthadonA/tree/main/gallery-bridge/relay)

   หรือจากคอมพิวเตอร์: `cd relay && npm install && npx wrangler deploy`
2. **ติดตั้งแอป** จากไฟล์ APK แล้วอนุญาตให้ดูรูป
3. **หน้า "ความเป็นส่วนตัว"** ปิดอัลบั้มที่ไม่อยากให้ Claude เห็น *ก่อน* เปิดการเชื่อมต่อ
4. **หน้า "เชื่อมต่อ"** ใส่ที่อยู่ relay แล้วเปิดสวิตช์
5. **ใน claude.ai** ไปที่ Customize > Connectors > Add custom connector วาง URL และเพิ่ม request header ชื่อ `Authorization` ด้วยค่าที่คัดลอกจากแอป

แล้วลองบอก Claude ว่า "ช่วยดูแกลเลอรีของฉันแล้วเสนอวิธีจัดหน่อย"

## Claude ทำอะไรได้

| เครื่องมือ | หน้าที่ |
|---|---|
| `gallery_summary` | จำนวนรูปต่ออัลบั้มและต่อเดือน |
| `search_photos` | ค้นตามวันที่ อัลบั้ม ชนิด ขนาด ชื่อไฟล์ ภาพหน้าจอ |
| `get_thumbnails` | ดูภาพย่อ (ปิดไว้จนกว่าคุณจะเปิด) |
| `find_duplicates` | หาไฟล์ที่เหมือนกันทุกไบต์ |
| `propose_plan` | เสนอแผนย้ายรูป รอคุณอนุมัติ |
| `list_plans` | ดูว่าแผนไหนอนุมัติแล้ว |

ไม่มีเครื่องมือลบรูป

## ความปลอดภัย

- มีกุญแจสองดอก ดอกของ Claude คำนวณทางเดียวจากดอกของมือถือ จึงใช้ปลอมเป็นมือถือไม่ได้ relay ไม่เก็บกุญแจหรือข้อมูลรูป แต่ข้อมูลทั้งหมดวิ่งผ่าน จึงควรใช้ relay ของคุณเอง
- อัลบั้มที่ซ่อนไว้จะไม่ปรากฏในเครื่องมือใดเลย
- ภาพย่อถูกเข้ารหัสใหม่ ไม่มีพิกัด GPS ติดไป
- ถ้ากุญแจหลุด กด "เปลี่ยนกุญแจ" กุญแจเก่าใช้ไม่ได้ทันที

## ข้อจำกัด

- ย้ายได้เฉพาะรูปใน `DCIM` และ `Pictures` เพราะ Android ไม่ให้แอปย้ายรูปกลับไปโฟลเดอร์อื่น เช่น `Download` หรือ WhatsApp
- "อัลบั้ม" คือโฟลเดอร์จริงในเครื่อง ถ้าใช้ Google Photos สำรองรูป อัลบั้มบนคลาวด์จะไม่เปลี่ยนตาม
- ยังหารูปเบลอ รูปคล้ายกัน และค้นตามสถานที่ไม่ได้
- ถ้าปิดจอทิ้งไว้นาน Android อาจพักการเชื่อมต่อ ให้เปิดแอปขึ้นมา

## สำหรับนักพัฒนา

- `core/` ตรรกะทั้งหมด (Kotlin ล้วน): `./gradlew :core:test`
- `app/` แอป Android: `./gradlew :app:assembleDebug` และ `./gradlew :app:connectedDebugAndroidTest`
- `relay/` Worker: `cd relay && npm test`
