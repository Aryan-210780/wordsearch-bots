package com.autobot.wordsearch

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PointF
import android.graphics.Rect
import com.google.mlkit.vision.text.Text
import kotlin.math.abs

data class SwipeMove(val word: String, val x1: Float, val y1: Float, val x2: Float, val y2: Float)
data class GridCell(val ch: Char, val cx: Float, val cy: Float)
data class SolveResult(
    val moves: List<SwipeMove>,
    val unsolvedWords: List<String>,
    val gridDetected: Boolean,
    val rowCenters: List<Float>,
    val colCenters: List<Float>,
    val grid: Array<Array<GridCell>>
)

private data class SweepCandidate(val key: String, val score: Int, val move: SwipeMove)

object PuzzleSolver {

    private val DIRS = arrayOf(
        intArrayOf(0, 1),   // Right
        intArrayOf(1, 0),   // Down
        intArrayOf(1, 1),   // Down-Right
        intArrayOf(1, -1),  // Down-Left
        intArrayOf(0, -1),  // Left
        intArrayOf(-1, 0),  // Up
        intArrayOf(-1, -1), // Up-Left
        intArrayOf(-1, 1)   // Up-Right
    )

    private val IGNORE_WORDS = setOf(
        "LEVEL", "SOLVED", "PLAYERS", "GET", "HINT", "HINTS", "NEXT",
        "PLAY", "CONTINUE", "SKIP", "CLOSE", "DONE", "SHOP", "STORE",
        "SETTINGS", "DAILY", "REWARD", "CLAIM", "COLLECT", "BONUS",
        "WORD", "SEARCH", "EXPLORER", "START", "STOP", "WORDS", "THE",
        "AND", "FOR", "GREAT", "AWESOME", "AMAZING", "EXCELLENT",
        "PERFECT", "WELL", "COMPLETE", "COMPLETED", "CLEARED", "FREE",
        "COINS", "WATCH", "VIDEO", "THANKS", "LATER", "NOW"
    )

    private val COMPLETE_KEYWORDS = listOf(
        "LEVEL COMPLETE", "LEVEL CLEARED", "NEXT LEVEL", "GREAT",
        "AWESOME", "AMAZING", "EXCELLENT", "WELL DONE", "PERFECT",
        "CONGRATULATIONS", "SUPERB", "FANTASTIC", "BRILLIANT"
    )

    private val ACTION_BUTTONS = setOf(
        "NEXT", "CONTINUE", "PLAY", "COLLECT", "CLAIM", "OK",
        "NO THANKS", "NOT NOW", "LATER", "SKIP", "CLOSE",
        "GOT IT", "ACCEPT", "TAP TO CONTINUE", "DONE"
    )

    // Common image-clue words in Word Search Explorer (animals, food, vehicles, objects, nature, etc.)
    private val COMMON_IMAGE_WORDS = listOf(
        // Animals
        "APE", "ANT", "BAT", "BEAR", "BEE", "BIRD", "BOAR", "BUG", "BULL", "CAMEL",
        "CAT", "CHICK", "CHIMP", "COBRA", "COW", "CRAB", "CRANE", "CROW", "DEER",
        "DOG", "DONKEY", "DOVE", "DUCK", "EAGLE", "EEL", "ELK", "FISH", "FLY", "FOX",
        "FROG", "GOAT", "GOOSE", "GORILLA", "HARE", "HAWK", "HEN", "HIPPO", "HORSE",
        "KOALA", "LAMB", "LION", "LIZARD", "LLAMA", "MOLE", "MONKEY", "MOOSE", "MOTH",
        "MOUSE", "MULE", "OTTER", "OWL", "OX", "PANDA", "PARROT", "PEACOCK", "PENGUIN",
        "PIG", "PIGEON", "PONY", "PUMA", "RABBIT", "RAT", "RAVEN", "RHINO", "ROBIN",
        "ROOSTER", "SEAL", "SHARK", "SHEEP", "SHRIMP", "SKUNK", "SLOTH", "SNAIL",
        "SNAKE", "SPIDER", "SQUID", "SQUIRREL", "STAG", "STORK", "SWAN", "TIGER",
        "TOAD", "TROUT", "TURKEY", "TURTLE", "WALRUS", "WASP", "WHALE", "WOLF", "WORM",
        "YAK", "ZEBRA", "GIRAFFE", "ELEPHANT", "DOLPHIN", "OCTOPUS", "CHEETAH",
        // Fruits & Food
        "APPLE", "APRICOT", "AVOCADO", "BACON", "BAGEL", "BANANA", "BEAN", "BEEF",
        "BERRY", "BREAD", "BROCCOLI", "BUN", "BURGER", "BUTTER", "CABBAGE", "CAKE",
        "CANDY", "CARROT", "CELERY", "CEREAL", "CHEESE", "CHERRY", "CHILI", "CHIPS",
        "CLOVE", "COCOA", "COCONUT", "COFFEE", "COOKIE", "CORN", "CREAM", "CUPCAKE",
        "CURRY", "DATE", "DONUT", "EGG", "FIG", "FLOUR", "FRIES", "FRUIT", "GARLIC",
        "GINGER", "GRAPE", "GRAVY", "GUAVA", "HAM", "HONEY", "HOTDOG", "ICE", "JAM",
        "JELLY", "JUICE", "KALE", "KIWI", "LEEK", "LEMON", "LETTUCE", "LIME", "LOAF",
        "MANGO", "MEAT", "MELON", "MILK", "MINT", "MUFFIN", "NOODLE", "NUT", "OAT",
        "OIL", "OLIVE", "ONION", "ORANGE", "PAPAYA", "PASTA", "PEACH", "PEANUT", "PEAR",
        "PEAS", "PECAN", "PEPPER", "PICKLE", "PIE", "PIZZA", "PLUM", "POPCORN", "PORK",
        "POTATO", "PRETZEL", "PUDDING", "PUMPKIN", "RADISH", "RAISIN", "RICE", "ROLL",
        "SALAD", "SALMON", "SALT", "SAUCE", "SAUSAGE", "SCONE", "SOUP", "SPINACH",
        "SQUASH", "STEAK", "STEW", "SUGAR", "SUSHI", "SYRUP", "TACO", "TEA", "TOAST",
        "TOFU", "TOMATO", "TUNA", "TURNIP", "WAFFLE", "WALNUT", "WATER", "WHEAT", "WINE", "YAM",
        // Vehicles & Travel
        "BIKE", "BOAT", "BUS", "CAB", "CANOE", "CAR", "CART", "COACH", "CYCLE", "FERRY",
        "JEEP", "JET", "KAYAK", "METRO", "MOPED", "PLANE", "RAFT", "ROCKET", "SCOOTER",
        "SHIP", "SLED", "SUBWAY", "TAXI", "TRACTOR", "TRAIN", "TRAM", "TRUCK", "VAN", "YACHT",
        // Nature & Weather
        "ASH", "BARK", "BEACH", "BRANCH", "BUSH", "CACTUS", "CAVE", "CLIFF", "CLOUD",
        "CORAL", "DAISY", "DESERT", "DEW", "DIRT", "DUNE", "EARTH", "FERN", "FIELD",
        "FIRE", "FLAME", "FLOOD", "FLOWER", "FOG", "FOREST", "FROST", "GARDEN", "GRASS",
        "HAIL", "HILL", "ISLAND", "IVY", "JUNGLE", "LAKE", "LAVA", "LEAF", "LILY", "LOG",
        "LOTUS", "MEADOW", "MIST", "MOON", "MOSS", "MOUNT", "MUD", "OAK", "OCEAN",
        "PALM", "PARK", "PATH", "PEAK", "PEBBLE", "PETAL", "PINE", "PLAIN", "PLANT",
        "POND", "RAIN", "REEF", "RIVER", "ROCK", "ROOT", "ROSE", "SAND", "SEA", "SEED",
        "SHADE", "SHELL", "SHORE", "SKY", "SLEET", "SMOKE", "SNOW", "SOIL", "SPRING",
        "STAR", "STEAM", "STEM", "STONE", "STORM", "STREAM", "SUN", "SWAMP", "THORN",
        "TIDE", "TREE", "TULIP", "TWIG", "VALLEY", "VINE", "WAVE", "WEED", "WELL", "WIND", "WOOD",
        // Objects, Home & Tools
        "ALARM", "ANCHOR", "AXE", "BAG", "BALL", "BALLOON", "BAND", "BANJO", "BARREL",
        "BASKET", "BATH", "BED", "BELL", "BELT", "BENCH", "BIN", "BLANKET", "BLENDER",
        "BLOCK", "BOARD", "BOLT", "BOMB", "BONE", "BOOK", "BOOT", "BOTTLE", "BOW", "BOWL",
        "BOX", "BRICK", "BRIDGE", "BROOM", "BRUSH", "BUCKET", "BULB", "BUTTON", "CABLE",
        "CAGE", "CAMERA", "CAMP", "CAN", "CANDLE", "CANE", "CANNON", "CAP", "CARD",
        "CARPET", "CASE", "CASTLE", "CHAIN", "CHAIR", "CHALK", "CHART", "CHESS", "CHEST",
        "CHIME", "CLAMP", "CLIP", "CLOCK", "CLOTH", "COAT", "COIN", "COMB", "COMPASS",
        "CONE", "CORD", "CORK", "COUCH", "CRATE", "CRAYON", "CRIB", "CROWN", "CRUTCH",
        "CUP", "CURTAIN", "CUSHION", "DESK", "DIAL", "DICE", "DISH", "DOLL", "DOOR",
        "DRAIN", "DRESS", "DRILL", "DRUM", "DRYER", "EASEL", "FAN", "FENCE", "FILE",
        "FILM", "FLAG", "FLASK", "FLUTE", "FOIL", "FOLDER", "FORK", "FRAME", "FRIDGE",
        "FUNNEL", "GATE", "GAUGE", "GEAR", "GEM", "GIFT", "GLASS", "GLOBE", "GLOVE",
        "GLUE", "GONG", "GOWN", "GRILL", "GUITAR", "HAMMER", "HANGER", "HARP", "HAT",
        "HELMET", "HINGE", "HOE", "HOOK", "HOOP", "HORN", "HOSE", "HOUSE", "IRON",
        "JACKET", "JAR", "JEANS", "JEWEL", "JUG", "KETTLE", "KEY", "KITE", "KNIFE",
        "KNOB", "KNOT", "LADDER", "LADLE", "LAMP", "LANCE", "LANTERN", "LAPTOP", "LATCH",
        "LEASH", "LENS", "LETTER", "LEVER", "LID", "LIGHT", "LOCK", "LOOM", "LUTE",
        "MAGNET", "MAIL", "MAP", "MARKER", "MASK", "MAT", "MATCH", "MEDAL", "MIRROR",
        "MITTEN", "MIXER", "MOP", "MOTOR", "MOUSE", "MUG", "NAIL", "NAPKIN", "NEEDLE",
        "NEST", "NET", "NOTE", "OAR", "ORGAN", "OVEN", "PAD", "PADDLE", "PAGE", "PAIL",
        "PAINT", "PAN", "PANTS", "PAPER", "PEARL", "PEG", "PEN", "PENCIL", "PHONE",
        "PHOTO", "PIANO", "PICK", "PILLOW", "PIN", "PIPE", "PITCHER", "PLATE", "PLIERS",
        "PLUG", "POCKET", "POLE", "POST", "POT", "POUCH", "PRISM", "PUMP", "PURSE",
        "QUILT", "RACK", "RADAR", "RADIO", "RAIL", "RAKE", "RAMP", "RAZOR", "REEL",
        "REMOTE", "RIBBON", "RING", "ROBE", "ROBOT", "ROD", "ROOF", "ROPE", "ROUTER",
        "RUG", "RULER", "SACK", "SADDLE", "SAFE", "SAIL", "SCALE", "SCARF", "SCHOOL",
        "SCOOP", "SCREEN", "SCREW", "SCROLL", "SEAT", "SHADE", "SHAWL", "SHEET", "SHELF",
        "SHIELD", "SHIRT", "SHOE", "SHORTS", "SHOVEL", "SHOWER", "SIGN", "SILK", "SINK",
        "SKATE", "SKI", "SKIRT", "SKULL", "SLIDE", "SLING", "SOAP", "SOCK", "SOFA",
        "SPADE", "SPEAKER", "SPEAR", "SPHERE", "SPINDLE", "SPONGE", "SPOOL", "SPOON",
        "SPRAY", "SPRING", "STAFF", "STAGE", "STAIR", "STAKE", "STAMP", "STAND", "STAPLE",
        "STATUE", "STICK", "STOOL", "STOVE", "STRAP", "STRAW", "STRING", "SUIT", "SWING",
        "SWITCH", "SWORD", "TABLE", "TABLET", "TACK", "TAG", "TANK", "TAPE", "TARGET",
        "TENT", "THREAD", "THRONE", "TICKET", "TIE", "TILE", "TIMER", "TIN", "TIRE",
        "TISSUE", "TOASTER", "TOILET", "TONGS", "TOOL", "TOOTH", "TOP", "TORCH", "TOWEL",
        "TOWER", "TOY", "TRAY", "TROPHY", "TROWEL", "TRUMPET", "TRUNK", "TUB", "TUBE",
        "TUNNEL", "UMBRELLA", "URN", "VALVE", "VASE", "VAULT", "VEIL", "VENT", "VEST",
        "VIAL", "VIOLIN", "VISOR", "WAGON", "WALL", "WALLET", "WAND", "WATCH", "WHEEL",
        "WHIP", "WHISK", "WHISTLE", "WICK", "WIG", "WINDOW", "WING", "WIRE", "WRENCH", "YARN", "ZIPPER",
        // Body & Misc
        "ANKLE", "ARM", "BACK", "BEARD", "BRAIN", "CHEEK", "CHEST", "CHIN", "EAR",
        "ELBOW", "EYE", "FACE", "FINGER", "FIST", "FOOT", "HAIR", "HAND", "HEAD",
        "HEART", "HEEL", "HIP", "JAW", "KNEE", "LEG", "LIP", "LUNG", "MOUTH", "NAIL",
        "NECK", "NOSE", "PALM", "RIB", "SHIN", "SKIN", "SKULL", "SMILE", "SPINE",
        "TEETH", "THUMB", "TOE", "TONGUE", "TOOTH", "WAIST", "WRIST",
        "ANGEL", "ARROW", "ATOM", "BABY", "BADGE", "BARN", "BRIDE", "CHEF", "CHURCH",
        "CIRCLE", "CLOWN", "CROSS", "CUBE", "DEVIL", "DOCTOR", "DRAGON", "ELF", "FAIRY",
        "FARM", "GHOST", "GIANT", "KING", "KNIGHT", "MAGIC", "MONEY", "MONSTER", "MUMMY",
        "MUSIC", "NINJA", "NURSE", "PILOT", "PIRATE", "POLICE", "PRINCE", "QUEEN",
        "SANTA", "SHERIFF", "SIREN", "SKULL", "SNOWMAN", "SOLDIER", "SPIRAL", "SQUARE",
        "STORE", "TEMPLE", "THIEF", "TROLL", "UNICORN", "VAMPIRE", "VIKING", "WITCH", "WIZARD", "ZOMBIE"
    )

    private val SIMILAR_GROUPS = listOf("OQCG0D", "IL1JT", "MNHW", "EFB", "PRB8", "UVY", "S5Z2", "KX", "A4")

    fun cleanBitmapForOcr(src: Bitmap): Bitmap {
        val w = src.width
        val h = src.height
        val pixels = IntArray(w * h)
        src.getPixels(pixels, 0, w, 0, 0, w, h)

        val topY = (h * 0.08f).toInt().coerceIn(0, h)
        val botY = (h * 0.90f).toInt().coerceIn(topY, h)
        val startIdx = topY * w
        val endIdx = botY * w

        for (i in startIdx until endIdx) {
            val p = pixels[i]
            val r = (p shr 16) and 0xFF
            val g = (p shr 8) and 0xFF
            val b = p and 0xFF
            val lum = (77 * r + 150 * g + 29 * b) shr 8
            pixels[i] = if (lum < 122) Color.BLACK else Color.WHITE
        }

        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        out.setPixels(pixels, 0, w, 0, 0, w, h)
        return out
    }

    private fun normalizeChar(raw: Char): Char {
        return when (raw.uppercaseChar()) {
            '0' -> 'O'
            '1', '|' -> 'I'
            '5' -> 'S'
            '8' -> 'B'
            '2' -> 'Z'
            '4' -> 'A'
            else -> raw.uppercaseChar()
        }
    }

    private fun charPenalty(a: Char, b: Char): Double {
        if (a == b) return 0.0
        for (g in SIMILAR_GROUPS) {
            if (g.contains(a) && g.contains(b)) return 0.45
        }
        return 1.0
    }

    private fun isWordFaded(bitmap: Bitmap, box: Rect): Boolean {
        val left = box.left.coerceIn(0, bitmap.width - 1)
        val top = box.top.coerceIn(0, bitmap.height - 1)
        val right = box.right.coerceIn(left + 1, bitmap.width)
        val bottom = box.bottom.coerceIn(top + 1, bitmap.height)
        val w = right - left
        val h = bottom - top
        if (w < 4 || h < 4) return false

        val pixels = IntArray(w * h)
        bitmap.getPixels(pixels, 0, w, left, top, w, h)

        val stepX = (w / 20).coerceAtLeast(1)
        val stepY = (h / 10).coerceAtLeast(1)

        var total = 0
        var darkCount = 0
        var brightSum = 0L
        var brightCount = 0

        var y = 0
        while (y < h) {
            val rowOff = y * w
            var x = 0
            while (x < w) {
                val p = pixels[rowOff + x]
                val lum = (77 * ((p shr 16) and 0xFF) + 150 * ((p shr 8) and 0xFF) + 29 * (p and 0xFF)) shr 8
                total++
                if (lum > 195) {
                    brightSum += lum
                    brightCount++
                }
                if (lum < 115) {
                    darkCount++
                }
                x += stepX
            }
            y += stepY
        }

        if (total == 0) return false
        val bgLum = if (brightCount > 0) brightSum / brightCount else 235L
        if (bgLum < 160L) return false

        return (darkCount.toFloat() / total.toFloat()) < 0.028f
    }

    fun isLevelComplete(visionText: Text, screenH: Int): Boolean {
        for (block in visionText.textBlocks) {
            for (line in block.lines) {
                val box = line.boundingBox ?: continue
                if (box.centerY() < screenH * 0.10f) continue
                val txt = line.text.uppercase().trim().replace(Regex("[^A-Z ]"), "")
                if (COMPLETE_KEYWORDS.any { txt.contains(it) }) {
                    return true
                }
            }
        }
        return false
    }

    fun findActionButton(visionText: Text, screenW: Int, screenH: Int): PointF? {
        for (block in visionText.textBlocks) {
            for (line in block.lines) {
                val txt = line.text.uppercase().trim().replace(Regex("[^A-Z ]"), "")
                val box = line.boundingBox ?: continue
                if (box.centerY() < screenH * 0.12f) continue
                if (ACTION_BUTTONS.any { txt == it || txt.startsWith("$it ") }) {
                    return PointF(box.centerX().toFloat(), box.centerY().toFloat())
                }
            }
        }
        return null
    }

    fun solve(visionText: Text, originalBitmap: Bitmap, screenW: Int, screenH: Int): SolveResult {
        val wordBankTop = screenH * 0.10f
        val wordBankBottom = screenH * 0.36f
        val gridTop = screenH * 0.28f
        val gridBottom = screenH * 0.88f

        val targetWords = linkedSetOf<String>()
        val rawCells = mutableListOf<GridCell>()

        for (block in visionText.textBlocks) {
            for (line in block.lines) {
                val lBox = line.boundingBox ?: continue
                val cy = lBox.centerY().toFloat()

                if (cy in wordBankTop..wordBankBottom) {
                    for (el in line.elements) {
                        val eBox = el.boundingBox ?: continue
                        val cleaned = el.text.map { normalizeChar(it) }
                            .filter { it in 'A'..'Z' }
                            .joinToString("")
                        if (cleaned.length >= 3 && cleaned !in IGNORE_WORDS) {
                            if (!isWordFaded(originalBitmap, eBox)) {
                                targetWords.add(cleaned)
                            }
                        }
                    }
                }

                if (cy in gridTop..gridBottom) {
                    for (el in line.elements) {
                        val eBox = el.boundingBox ?: continue
                        if (eBox.height() < screenH * 0.015f || eBox.height() > screenH * 0.095f) continue
                        val symbols = el.symbols
                        if (symbols.isNotEmpty()) {
                            for (sym in symbols) {
                                val sBox = sym.boundingBox ?: continue
                                val ch = sym.text.firstOrNull()?.let { normalizeChar(it) } ?: continue
                                if (ch in 'A'..'Z') {
                                    rawCells.add(GridCell(ch, sBox.centerX().toFloat(), sBox.centerY().toFloat()))
                                }
                            }
                        } else {
                            val txt = el.text.map { normalizeChar(it) }.filter { it in 'A'..'Z' }
                            if (txt.isEmpty()) continue
                            val step = eBox.width().toFloat() / txt.size
                            txt.forEachIndexed { idx, ch ->
                                rawCells.add(GridCell(ch, eBox.left + step * (idx + 0.5f), eBox.centerY().toFloat()))
                            }
                        }
                    }
                }
            }
        }

        if (rawCells.size < 16) {
            return SolveResult(emptyList(), targetWords.toList(), false, emptyList(), emptyList(), emptyArray())
        }

        val rowCenters = clusterCenters(rawCells.map { it.cy }, screenH * 0.025f, minCount = 3)
        val mainRowCenters = keepLargestContiguous(rowCenters, maxGapFactor = 2.0f)
        if (mainRowCenters.size < 4) {
            return SolveResult(emptyList(), targetWords.toList(), false, emptyList(), emptyList(), emptyArray())
        }

        val rowTol = if (mainRowCenters.size >= 2) medianSpacing(mainRowCenters) * 0.48f else screenH * 0.03f
        val minY = mainRowCenters.first() - rowTol
        val maxY = mainRowCenters.last() + rowTol
        val gridCells = rawCells.filter { it.cy in minY..maxY }

        val colCenters = clusterCenters(gridCells.map { it.cx }, screenW * 0.035f, minCount = 2)
        val mainColCenters = keepLargestContiguous(colCenters, maxGapFactor = 2.0f)
        if (mainColCenters.size < 4) {
            return SolveResult(emptyList(), targetWords.toList(), false, emptyList(), emptyList(), emptyArray())
        }

        val colTol = if (mainColCenters.size >= 2) medianSpacing(mainColCenters) * 0.48f else screenW * 0.045f

        val rCount = mainRowCenters.size
        val cCount = mainColCenters.size
        val grid = Array(rCount) { r ->
            Array(cCount) { c ->
                GridCell('?', mainColCenters[c], mainRowCenters[r])
            }
        }
        val distGrid = Array(rCount) { FloatArray(cCount) { Float.MAX_VALUE } }

        for (cell in gridCells) {
            val r = nearestIndex(mainRowCenters, cell.cy)
            val c = nearestIndex(mainColCenters, cell.cx)
            val dy = abs(mainRowCenters[r] - cell.cy)
            val dx = abs(mainColCenters[c] - cell.cx)
            if (dy <= rowTol && dx <= colTol) {
                val dist = dx * dx + dy * dy
                if (dist < distGrid[r][c]) {
                    distGrid[r][c] = dist
                    grid[r][c] = cell
                }
            }
        }

        if (targetWords.isEmpty()) {
            return SolveResult(emptyList(), emptyList(), true, mainRowCenters, mainColCenters, grid)
        }

        val moves = mutableListOf<SwipeMove>()
        for (word in targetWords) {
            val exact = findWord(word, grid, maxDiff = 0, maxWildcards = 0)
            if (exact != null) {
                moves.add(exact)
                continue
            }
            val maxDiff = when {
                word.length >= 7 -> 2
                word.length >= 4 -> 1
                else -> 0
            }
            val maxWild = when {
                word.length >= 6 -> 2
                word.length >= 3 -> 1
                else -> 0
            }
            val fuzzy = findWord(word, grid, maxDiff = maxDiff, maxWildcards = maxWild)
            if (fuzzy != null) moves.add(fuzzy)
        }
        return SolveResult(moves, targetWords.toList(), true, mainRowCenters, mainColCenters, grid)
    }

    /**
     * Scans the grid against the built-in common image-clue dictionary (exact matches only, fast!).
     */
    fun findDictionaryMoves(grid: Array<Array<GridCell>>, alreadySwept: MutableSet<String>): List<SwipeMove> {
        val rCount = grid.size
        if (rCount < 4) return emptyList()
        val cCount = grid[0].size
        if (cCount < 4) return emptyList()
        val maxDim = maxOf(rCount, cCount)

        val moves = mutableListOf<SwipeMove>()
        for (word in COMMON_IMAGE_WORDS) {
            if (word.length > maxDim) continue
            val hit = findWord(word, grid, maxDiff = 0, maxWildcards = 0) ?: continue
            val key = "DICT_${word}_${hit.x1.toInt()}_${hit.y1.toInt()}"
            if (alreadySwept.add(key)) {
                moves.add(hit)
            }
        }
        // Longer words first (more likely to be real puzzle targets)
        return moves.sortedByDescending { it.word.length }
    }

    /**
     * Smart Anchored Sweep: for missed text words, ranks candidate segments by how many
     * letters match (first/last letter weighted higher) so missed words are found in seconds!
     */
    fun generateAnchoredSweepBatch(
        grid: Array<Array<GridCell>>,
        missedWords: List<String>,
        alreadySwept: MutableSet<String>,
        batchSize: Int = 45
    ): List<SwipeMove> {
        val rCount = grid.size
        if (rCount < 4) return emptyList()
        val cCount = grid[0].size
        if (cCount < 4) return emptyList()

        val candidates = mutableListOf<SweepCandidate>()
        val seenInBatch = hashSetOf<String>()

        for (word in missedWords) {
            val len = word.length
            if (len < 3 || len > maxOf(rCount, cCount)) continue
            for (r in 0 until rCount) {
                for (c in 0 until cCount) {
                    for (d in DIRS) {
                        val er = r + d[0] * (len - 1)
                        val ec = c + d[1] * (len - 1)
                        if (er !in 0 until rCount || ec !in 0 until cCount) continue
                        val key = "$r,$c->$er,$ec"
                        if (key in alreadySwept || !seenInBatch.add(key)) continue

                        var score = 0
                        for (k in 0 until len) {
                            val gc = grid[r + d[0] * k][c + d[1] * k].ch
                            val wc = word[k]
                            if (gc == wc) {
                                score += if (k == 0 || k == len - 1) 4 else 3
                            } else if (gc == '?') {
                                score += 1
                            } else if (charPenalty(gc, wc) < 0.6) {
                                score += 2
                            }
                        }
                        if (score >= 2) {
                            val s = grid[r][c]
                            val e = grid[er][ec]
                            candidates.add(SweepCandidate(key, score, SwipeMove("AN_$len", s.cx, s.cy, e.cx, e.cy)))
                        }
                    }
                }
            }
        }

        if (candidates.isEmpty()) return emptyList()
        candidates.sortByDescending { it.score }

        val out = mutableListOf<SwipeMove>()
        for (cand in candidates) {
            if (alreadySwept.add(cand.key)) {
                out.add(cand.move)
                if (out.size >= batchSize) break
            }
        }
        return out
    }

    /**
     * Generates fast brute-force swipe segments for photo-clue levels or leftover words.
     */
    fun generateSweepBatch(
        rowCenters: List<Float>,
        colCenters: List<Float>,
        targetLengths: List<Int>,
        alreadySwept: MutableSet<String>,
        batchSize: Int = 55
    ): List<SwipeMove> {
        val rCount = rowCenters.size
        val cCount = colCenters.size
        if (rCount < 4 || cCount < 4) return emptyList()

        val maxDim = maxOf(rCount, cCount)
        val lengths = if (targetLengths.isNotEmpty()) {
            targetLengths.distinct().filter { it in 3..maxDim }
        } else {
            listOf(5, 4, 6, 3, 7, 8, 9).filter { it <= maxDim }
        }

        val batch = mutableListOf<SwipeMove>()
        for (len in lengths) {
            for (d in DIRS) {
                for (r in 0 until rCount) {
                    val er = r + d[0] * (len - 1)
                    if (er !in 0 until rCount) continue
                    for (c in 0 until cCount) {
                        val ec = c + d[1] * (len - 1)
                        if (ec !in 0 until cCount) continue
                        val key = "$r,$c->$er,$ec"
                        if (alreadySwept.add(key)) {
                            batch.add(
                                SwipeMove(
                                    word = "SW_$len",
                                    x1 = colCenters[c],
                                    y1 = rowCenters[r],
                                    x2 = colCenters[ec],
                                    y2 = rowCenters[er]
                                )
                            )
                            if (batch.size >= batchSize) return batch
                        }
                    }
                }
            }
        }
        return batch
    }

    private fun clusterCenters(values: List<Float>, tol: Float, minCount: Int): List<Float> {
        if (values.isEmpty()) return emptyList()
        val sorted = values.sorted()
        val clusters = mutableListOf<MutableList<Float>>()
        for (v in sorted) {
            val last = clusters.lastOrNull()
            if (last != null && abs(last.average().toFloat() - v) <= tol) {
                last.add(v)
            } else {
                clusters.add(mutableListOf(v))
            }
        }
        return clusters.filter { it.size >= minCount }.map { it.average().toFloat() }.sorted()
    }

    private fun medianSpacing(sorted: List<Float>): Float {
        if (sorted.size < 2) return 0f
        val gaps = (1 until sorted.size).map { sorted[it] - sorted[it - 1] }.sorted()
        return gaps[gaps.size / 2]
    }

    private fun keepLargestContiguous(sorted: List<Float>, maxGapFactor: Float): List<Float> {
        if (sorted.size < 3) return sorted
        val med = medianSpacing(sorted)
        if (med <= 1f) return sorted
        val groups = mutableListOf<MutableList<Float>>()
        var cur = mutableListOf(sorted[0])
        for (i in 1 until sorted.size) {
            if (sorted[i] - sorted[i - 1] <= med * maxGapFactor) {
                cur.add(sorted[i])
            } else {
                groups.add(cur)
                cur = mutableListOf(sorted[i])
            }
        }
        groups.add(cur)
        return groups.maxByOrNull { it.size } ?: sorted
    }

    private fun nearestIndex(sorted: List<Float>, target: Float): Int {
        var bestIdx = 0
        var bestDist = abs(sorted[0] - target)
        for (i in 1 until sorted.size) {
            val d = abs(sorted[i] - target)
            if (d < bestDist) {
                bestDist = d
                bestIdx = i
            }
        }
        return bestIdx
    }

    private fun findWord(
        word: String,
        grid: Array<Array<GridCell>>,
        maxDiff: Int,
        maxWildcards: Int
    ): SwipeMove? {
        val rCount = grid.size
        val cCount = grid[0].size
        val len = word.length
        var bestMove: SwipeMove? = null
        var bestPenalty = Double.MAX_VALUE

        for (r in 0 until rCount) {
            for (c in 0 until cCount) {
                for (d in DIRS) {
                    val er = r + d[0] * (len - 1)
                    val ec = c + d[1] * (len - 1)
                    if (er !in 0 until rCount || ec !in 0 until cCount) continue

                    var diffs = 0
                    var wilds = 0
                    var penalty = 0.0
                    for (k in 0 until len) {
                        val gc = grid[r + d[0] * k][c + d[1] * k].ch
                        val wc = word[k]
                        if (gc == '?') {
                            wilds++
                            if (wilds > maxWildcards) {
                                penalty = 999.0
                                break
                            }
                            penalty += 0.35
                        } else if (gc != wc) {
                            diffs++
                            if (diffs > maxDiff) {
                                penalty = 999.0
                                break
                            }
                            penalty += charPenalty(gc, wc)
                        }
                    }
                    val matched = len - diffs - wilds
                    val minMatched = if (len <= 3) 2 else (len - 2).coerceAtLeast(3)
                    if (penalty < 999.0 && matched >= minMatched && penalty < bestPenalty) {
                        bestPenalty = penalty
                        val start = grid[r][c]
                        val end = grid[er][ec]
                        bestMove = SwipeMove(word, start.cx, start.cy, end.cx, end.cy)
                        if (penalty == 0.0) return bestMove
                    }
                }
            }
        }
        return bestMove
    }

    /**
     * Matches pipe-separated or plain candidate words (from offline Image Labeling or Cloud AI)
     * against the detected grid (or an AI-supplied grid mapped onto our row/col centers).
     */
    private fun interpolateCenters(start: Float, end: Float, count: Int): List<Float> {
        if (count <= 0) return emptyList()
        if (count == 1) return listOf((start + end) / 2f)
        val step = (end - start) / count
        return List(count) { i -> start + step * (i + 0.5f) }
    }

    fun matchCandidateWords(
        entries: List<String>,
        ocrGrid: Array<Array<GridCell>>,
        aiGridRows: List<String>,
        rowCenters: List<Float>,
        colCenters: List<Float>,
        alreadyTried: MutableSet<String>,
        aiBox: FloatArray? = null,
        screenW: Int = 1080,
        screenH: Int = 2400
    ): List<SwipeMove> {
        val aiR = aiGridRows.size
        val aiC = aiGridRows.firstOrNull()?.length ?: 0
        val aiUniform = aiR >= 4 && aiC >= 4 && aiGridRows.all { it.length == aiC }

        val activeGrid = when {
            aiUniform && aiR == rowCenters.size && aiC == colCenters.size -> {
                Array(aiR) { r -> Array(aiC) { c -> GridCell(aiGridRows[r][c], colCenters[c], rowCenters[r]) } }
            }
            aiUniform && rowCenters.size >= 2 && colCenters.size >= 2 -> {
                // Estimate outer edges from ML Kit centers and interpolate AI's exact grid
                val rStep = (rowCenters.last() - rowCenters.first()) / (rowCenters.size - 1)
                val cStep = (colCenters.last() - colCenters.first()) / (colCenters.size - 1)
                val rc = interpolateCenters(rowCenters.first() - rStep / 2f, rowCenters.last() + rStep / 2f, aiR)
                val cc = interpolateCenters(colCenters.first() - cStep / 2f, colCenters.last() + cStep / 2f, aiC)
                Array(aiR) { r -> Array(aiC) { c -> GridCell(aiGridRows[r][c], cc[c], rc[r]) } }
            }
            aiUniform && aiBox != null -> {
                val rc = interpolateCenters(aiBox[0] * screenH, aiBox[2] * screenH, aiR)
                val cc = interpolateCenters(aiBox[1] * screenW, aiBox[3] * screenW, aiC)
                Array(aiR) { r -> Array(aiC) { c -> GridCell(aiGridRows[r][c], cc[c], rc[r]) } }
            }
            else -> ocrGrid
        }

        if (activeGrid.size < 4 || activeGrid[0].size < 4) return emptyList()
        val moves = mutableListOf<SwipeMove>()

        for (entry in entries) {
            val alts = entry.split('|', ' ')
                .map { it.uppercase().replace(Regex("[^A-Z]"), "") }
                .filter { it.length >= 3 && it !in IGNORE_WORDS }
                .sortedByDescending { it.length }

            for (w in alts) {
                val exact = findWord(w, activeGrid, maxDiff = 0, maxWildcards = 0)
                if (exact != null) {
                    val key = "CAND_${w}_${exact.x1.toInt()}_${exact.y1.toInt()}"
                    if (alreadyTried.add(key)) moves.add(exact)
                    break
                }
                val maxDiff = if (w.length >= 6) 2 else if (w.length >= 4) 1 else 0
                val fuzzy = if (maxDiff > 0) findWord(w, activeGrid, maxDiff = maxDiff, maxWildcards = 1) else null
                if (fuzzy != null) {
                    val key = "CAND_${w}_${fuzzy.x1.toInt()}_${fuzzy.y1.toInt()}"
                    if (alreadyTried.add(key)) moves.add(fuzzy)
                    break
                }
            }
        }
        return moves
    }

}
