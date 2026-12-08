package chat.simplex.common.views.usersettings

import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.Icon
import androidx.compose.material.IconButton
import androidx.compose.material.MaterialTheme
import androidx.compose.material.Text
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Search
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import chat.simplex.common.platform.*
import chat.simplex.common.views.helpers.HapticPattern
import chat.simplex.common.views.helpers.RichHaptics
import chat.simplex.common.views.helpers.expressivePress
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File

enum class StoryEmojiCategory(val icon: String, val label: String) {
  RECENT("🕒", "Recent"),
  FACES("😀", "Faces"),
  LOVE("❤️", "Love"),
  GESTURES("👍", "Hands"),
  VIBES("🔥", "Vibes"),
  ANIMALS("🐾", "Nature"),
  FOOD("🍕", "Food"),
  ACTIVITIES("🎉", "Fun"),
  SYMBOLS("✨", "Symbols")
}

data class StoryEmojiItem(
  val emoji: String,
  val category: StoryEmojiCategory,
  val keywords: String
)

object StoryEmojiCatalog {
  val quickDefaults: List<String> = listOf("❤️", "🔥", "😂", "😮", "😢", "👏", "👍")

  val all: List<StoryEmojiItem> = listOf(
    // FACES
    StoryEmojiItem("😀", StoryEmojiCategory.FACES, "grin smile happy улыбка радость смайл"),
    StoryEmojiItem("😃", StoryEmojiCategory.FACES, "smile happy joy улыбка счастлив весело"),
    StoryEmojiItem("😄", StoryEmojiCategory.FACES, "laugh happy smile смех улыбка радость"),
    StoryEmojiItem("😁", StoryEmojiCategory.FACES, "grin teeth happy ухмылка зубы рад"),
    StoryEmojiItem("😆", StoryEmojiCategory.FACES, "laugh xd haha хаха смех ржач"),
    StoryEmojiItem("😅", StoryEmojiCategory.FACES, "sweat smile nervous awkward неловко пот фух"),
    StoryEmojiItem("🤣", StoryEmojiCategory.FACES, "rofl lol lmao laugh ржу ржач угар смех слезы"),
    StoryEmojiItem("😂", StoryEmojiCategory.FACES, "joy tears laugh lol смех слезы угар хаха"),
    StoryEmojiItem("🙂", StoryEmojiCategory.FACES, "slight smile ok нормально улыбка"),
    StoryEmojiItem("🙃", StoryEmojiCategory.FACES, "upside down sarcasm сарказм перевернутый"),
    StoryEmojiItem("😉", StoryEmojiCategory.FACES, "wink flirt подмигивание флирт"),
    StoryEmojiItem("😊", StoryEmojiCategory.FACES, "blush cute warm smile мило стеснение тепло"),
    StoryEmojiItem("😇", StoryEmojiCategory.FACES, "angel innocent halo ангел святой нимб"),
    StoryEmojiItem("🥰", StoryEmojiCategory.FACES, "love hearts adore обожаю любовь сердечки мило"),
    StoryEmojiItem("😍", StoryEmojiCategory.FACES, "heart eyes love crush влюблен восторг любовь"),
    StoryEmojiItem("🤩", StoryEmojiCategory.FACES, "star struck wow amazed восторг звезды вау супер"),
    StoryEmojiItem("😘", StoryEmojiCategory.FACES, "kiss love muah поцелуй чмок любовь"),
    StoryEmojiItem("😗", StoryEmojiCategory.FACES, "kiss whistle поцелуй свист"),
    StoryEmojiItem("😚", StoryEmojiCategory.FACES, "kiss blush cute поцелуй мило"),
    StoryEmojiItem("😋", StoryEmojiCategory.FACES, "yum tasty delicious вкусно ням язык"),
    StoryEmojiItem("😛", StoryEmojiCategory.FACES, "tongue playful tease язык дразнит"),
    StoryEmojiItem("😜", StoryEmojiCategory.FACES, "crazy wink tongue прикол дурачусь язык"),
    StoryEmojiItem("🤪", StoryEmojiCategory.FACES, "zany goofy crazy сумасшедший дурачок угар"),
    StoryEmojiItem("😝", StoryEmojiCategory.FACES, "squint tongue haha язык прикол"),
    StoryEmojiItem("🤑", StoryEmojiCategory.FACES, "money rich dollar деньги богатство бабки"),
    StoryEmojiItem("🤗", StoryEmojiCategory.FACES, "hug warm embrace обнимашки обнять"),
    StoryEmojiItem("🤭", StoryEmojiCategory.FACES, "oops giggle shy ой хихи секрет"),
    StoryEmojiItem("🤫", StoryEmojiCategory.FACES, "shh quiet secret тихо тсс секрет"),
    StoryEmojiItem("🤔", StoryEmojiCategory.FACES, "think hmm wonder думаю хмм задумчивый"),
    StoryEmojiItem("🫡", StoryEmojiCategory.FACES, "salute respect yes sir честь уважение есть"),
    StoryEmojiItem("🤐", StoryEmojiCategory.FACES, "zip mouth silent молчу замок рот"),
    StoryEmojiItem("🤨", StoryEmojiCategory.FACES, "raised eyebrow sus doubt подозрение сомнение бровь"),
    StoryEmojiItem("😐", StoryEmojiCategory.FACES, "neutral poker face без эмоций покерфейс"),
    StoryEmojiItem("😑", StoryEmojiCategory.FACES, "expressionless bruh мда блин пофиг"),
    StoryEmojiItem("😶", StoryEmojiCategory.FACES, "speechless no mouth без слов немой"),
    StoryEmojiItem("🫥", StoryEmojiCategory.FACES, "invisible dotted hide невидимка исчез"),
    StoryEmojiItem("😏", StoryEmojiCategory.FACES, "smirk sly flirty ухмылка хитрый намек"),
    StoryEmojiItem("😒", StoryEmojiCategory.FACES, "unamused annoyed meh недоволен скепсис"),
    StoryEmojiItem("🙄", StoryEmojiCategory.FACES, "eye roll whatever закатил глаза ну да"),
    StoryEmojiItem("😬", StoryEmojiCategory.FACES, "grimace cringe awkward кринж неловко оскал"),
    StoryEmojiItem("😮‍💨", StoryEmojiCategory.FACES, "exhale relief sigh выдох фух устал"),
    StoryEmojiItem("🤥", StoryEmojiCategory.FACES, "lie pinocchio ложь врешь пиноккио"),
    StoryEmojiItem("😌", StoryEmojiCategory.FACES, "relieved peaceful calm спокойствие облегчение"),
    StoryEmojiItem("😔", StoryEmojiCategory.FACES, "pensive sad down грусть печаль уныние"),
    StoryEmojiItem("😪", StoryEmojiCategory.FACES, "sleepy tired сонный устал"),
    StoryEmojiItem("🤤", StoryEmojiCategory.FACES, "drool yum want слюни хочу вкусно"),
    StoryEmojiItem("😴", StoryEmojiCategory.FACES, "sleep zzz tired сплю сон устал"),
    StoryEmojiItem("😷", StoryEmojiCategory.FACES, "mask sick болею маска"),
    StoryEmojiItem("🤒", StoryEmojiCategory.FACES, "fever sick thermometer температура болею"),
    StoryEmojiItem("🤕", StoryEmojiCategory.FACES, "hurt bandage pain боль травма повязка"),
    StoryEmojiItem("🤢", StoryEmojiCategory.FACES, "nausea gross sick тошнит фу гадость"),
    StoryEmojiItem("🤮", StoryEmojiCategory.FACES, "vomit puke gross рвота фу отвратительно"),
    StoryEmojiItem("🤧", StoryEmojiCategory.FACES, "sneeze cold чих простуда"),
    StoryEmojiItem("🥵", StoryEmojiCategory.FACES, "hot heat sweat жарко горячо огонь"),
    StoryEmojiItem("🥶", StoryEmojiCategory.FACES, "cold freeze ice холодно замерз лед"),
    StoryEmojiItem("🥴", StoryEmojiCategory.FACES, "woozy dizzy drunk пьяный кружится голова"),
    StoryEmojiItem("😵", StoryEmojiCategory.FACES, "dizzy knockout шок нокаут голова"),
    StoryEmojiItem("🤯", StoryEmojiCategory.FACES, "mind blown explode shock взрыв мозга шок вау"),
    StoryEmojiItem("🤠", StoryEmojiCategory.FACES, "cowboy hat yeehaw ковбой шляпа"),
    StoryEmojiItem("🥳", StoryEmojiCategory.FACES, "party celebrate birthday праздник туса день рождения"),
    StoryEmojiItem("🥸", StoryEmojiCategory.FACES, "disguise glasses incognito маскировка очки инкогнито"),
    StoryEmojiItem("😎", StoryEmojiCategory.FACES, "cool sunglasses boss круто очки босс стиль"),
    StoryEmojiItem("🤓", StoryEmojiCategory.FACES, "nerd smart glasses ботан умный очки"),
    StoryEmojiItem("🧐", StoryEmojiCategory.FACES, "monocle inspect hmm монокль проверка расследование"),
    StoryEmojiItem("😕", StoryEmojiCategory.FACES, "confused unsure смущен непонятно"),
    StoryEmojiItem("😟", StoryEmojiCategory.FACES, "worried anxious волнение тревога"),
    StoryEmojiItem("🙁", StoryEmojiCategory.FACES, "frown sad грустно"),
    StoryEmojiItem("😮", StoryEmojiCategory.FACES, "wow surprised open mouth ого вау удивление"),
    StoryEmojiItem("😯", StoryEmojiCategory.FACES, "hushed surprised удивлен ой"),
    StoryEmojiItem("😲", StoryEmojiCategory.FACES, "astonished shocked шок обалдеть"),
    StoryEmojiItem("😳", StoryEmojiCategory.FACES, "flushed embarrassed shock покраснел стыдно шок"),
    StoryEmojiItem("🥺", StoryEmojiCategory.FACES, "pleading puppy eyes cute пожалуйста мило умоляю"),
    StoryEmojiItem("🥹", StoryEmojiCategory.FACES, "holding tears touched умиление трогательно слезы радости"),
    StoryEmojiItem("😦", StoryEmojiCategory.FACES, "frown open worried испуг"),
    StoryEmojiItem("😨", StoryEmojiCategory.FACES, "fearful scared страх ужас"),
    StoryEmojiItem("😰", StoryEmojiCategory.FACES, "anxious sweat nervous тревога пот страшно"),
    StoryEmojiItem("😥", StoryEmojiCategory.FACES, "sad relieved грустно облегчение"),
    StoryEmojiItem("😢", StoryEmojiCategory.FACES, "cry tear sad плач слеза грусть"),
    StoryEmojiItem("😭", StoryEmojiCategory.FACES, "sob loudly cry рыдаю плачу слезы горе"),
    StoryEmojiItem("😱", StoryEmojiCategory.FACES, "scream horror shock крик ужас шок"),
    StoryEmojiItem("😖", StoryEmojiCategory.FACES, "confounded frustrated досада"),
    StoryEmojiItem("😣", StoryEmojiCategory.FACES, "persevere struggle терплю тяжело"),
    StoryEmojiItem("😞", StoryEmojiCategory.FACES, "disappointed sad разочарование грусть"),
    StoryEmojiItem("😓", StoryEmojiCategory.FACES, "downcast sweat tired устал пот"),
    StoryEmojiItem("😩", StoryEmojiCategory.FACES, "weary exhausted утомился капец"),
    StoryEmojiItem("😫", StoryEmojiCategory.FACES, "tired whine устал нет сил"),
    StoryEmojiItem("🥱", StoryEmojiCategory.FACES, "yawn boring sleepy зеваю скучно спать"),
    StoryEmojiItem("😤", StoryEmojiCategory.FACES, "triumph steam angry пар злюсь фырк"),
    StoryEmojiItem("😡", StoryEmojiCategory.FACES, "angry rage mad злость ярость бесит"),
    StoryEmojiItem("😠", StoryEmojiCategory.FACES, "angry annoyed сердитый злой"),
    StoryEmojiItem("🤬", StoryEmojiCategory.FACES, "swear curse furious мат бесит ярость"),
    StoryEmojiItem("😈", StoryEmojiCategory.FACES, "devil purple naughty черт дьявол хитрый"),
    StoryEmojiItem("👿", StoryEmojiCategory.FACES, "angry devil демон злой черт"),
    StoryEmojiItem("💀", StoryEmojiCategory.FACES, "skull dead rip lmao череп умер капец угар"),
    StoryEmojiItem("☠️", StoryEmojiCategory.FACES, "skull crossbones danger череп кости опасность"),
    StoryEmojiItem("💩", StoryEmojiCategory.FACES, "poop crap shit какашка дерьмо"),
    StoryEmojiItem("🤡", StoryEmojiCategory.FACES, "clown joke meme клоун цирк мем"),
    StoryEmojiItem("👻", StoryEmojiCategory.FACES, "ghost boo spooky призрак буу"),
    StoryEmojiItem("👽", StoryEmojiCategory.FACES, "alien ufo инопланетянин нло"),
    StoryEmojiItem("🤖", StoryEmojiCategory.FACES, "robot ai bot робот бот ии"),

    // LOVE
    StoryEmojiItem("❤️", StoryEmojiCategory.LOVE, "red heart love like сердце любовь лайк"),
    StoryEmojiItem("🩷", StoryEmojiCategory.LOVE, "pink heart love cute розовое сердце любовь"),
    StoryEmojiItem("🧡", StoryEmojiCategory.LOVE, "orange heart оранжевое сердце"),
    StoryEmojiItem("💛", StoryEmojiCategory.LOVE, "yellow heart friendship желтое сердце дружба"),
    StoryEmojiItem("💚", StoryEmojiCategory.LOVE, "green heart зеленое сердце"),
    StoryEmojiItem("💙", StoryEmojiCategory.LOVE, "blue heart синее сердце"),
    StoryEmojiItem("🩵", StoryEmojiCategory.LOVE, "light blue heart голубое сердце"),
    StoryEmojiItem("💜", StoryEmojiCategory.LOVE, "purple heart фиолетовое сердце"),
    StoryEmojiItem("🖤", StoryEmojiCategory.LOVE, "black heart dark черное сердце"),
    StoryEmojiItem("🤍", StoryEmojiCategory.LOVE, "white heart pure белое сердце"),
    StoryEmojiItem("🤎", StoryEmojiCategory.LOVE, "brown heart коричневое сердце"),
    StoryEmojiItem("💔", StoryEmojiCategory.LOVE, "broken heart sad breakup разбитое сердце боль"),
    StoryEmojiItem("❤️‍🔥", StoryEmojiCategory.LOVE, "heart on fire passion горячее сердце страсть огонь"),
    StoryEmojiItem("❤️‍🩹", StoryEmojiCategory.LOVE, "mending heart heal заживающее сердце поддержка"),
    StoryEmojiItem("💕", StoryEmojiCategory.LOVE, "two hearts love два сердца любовь"),
    StoryEmojiItem("💞", StoryEmojiCategory.LOVE, "revolving hearts love кружащиеся сердца"),
    StoryEmojiItem("💓", StoryEmojiCategory.LOVE, "beating heart пульс сердце"),
    StoryEmojiItem("💗", StoryEmojiCategory.LOVE, "growing heart love сердце"),
    StoryEmojiItem("💖", StoryEmojiCategory.LOVE, "sparkling heart блестящее сердце"),
    StoryEmojiItem("💘", StoryEmojiCategory.LOVE, "cupid arrow heart стрела купидон любовь"),
    StoryEmojiItem("💝", StoryEmojiCategory.LOVE, "gift heart ribbon сердце подарок"),
    StoryEmojiItem("💋", StoryEmojiCategory.LOVE, "kiss lips поцелуй губы"),
    StoryEmojiItem("💌", StoryEmojiCategory.LOVE, "love letter валентинка письмо любовь"),
    StoryEmojiItem("🫶", StoryEmojiCategory.LOVE, "heart hands love руки сердце благодарность"),

    // GESTURES
    StoryEmojiItem("👍", StoryEmojiCategory.GESTURES, "thumbs up like yes ok класс лайк да ок супер"),
    StoryEmojiItem("👎", StoryEmojiCategory.GESTURES, "thumbs down dislike no дизлайк нет плохо"),
    StoryEmojiItem("👏", StoryEmojiCategory.GESTURES, "clap applause bravo аплодисменты браво молодец"),
    StoryEmojiItem("🙌", StoryEmojiCategory.GESTURES, "raising hands hooray ура победа супер"),
    StoryEmojiItem("👐", StoryEmojiCategory.GESTURES, "open hands hug открытые ладони"),
    StoryEmojiItem("🤝", StoryEmojiCategory.GESTURES, "handshake deal agree рукопожатие договорились сделка"),
    StoryEmojiItem("🙏", StoryEmojiCategory.GESTURES, "pray please thanks спасибо пожалуйста молюсь"),
    StoryEmojiItem("✌️", StoryEmojiCategory.GESTURES, "peace victory мир победа виктори"),
    StoryEmojiItem("🤞", StoryEmojiCategory.GESTURES, "crossed fingers luck удача скрестил пальцы"),
    StoryEmojiItem("🤟", StoryEmojiCategory.GESTURES, "love you rock люблю рок"),
    StoryEmojiItem("🤘", StoryEmojiCategory.GESTURES, "rock metal horns рок металл коза"),
    StoryEmojiItem("🤙", StoryEmojiCategory.GESTURES, "call me shaka chill позвони шака чилл"),
    StoryEmojiItem("👌", StoryEmojiCategory.GESTURES, "ok perfect fine ок идеально отлично"),
    StoryEmojiItem("🤌", StoryEmojiCategory.GESTURES, "pinched fingers italian chef идеально шедевр"),
    StoryEmojiItem("🤏", StoryEmojiCategory.GESTURES, "tiny little bit чуть-чуть мало"),
    StoryEmojiItem("👈", StoryEmojiCategory.GESTURES, "point left влево"),
    StoryEmojiItem("👉", StoryEmojiCategory.GESTURES, "point right вправо"),
    StoryEmojiItem("👆", StoryEmojiCategory.GESTURES, "point up вверх"),
    StoryEmojiItem("👇", StoryEmojiCategory.GESTURES, "point down вниз"),
    StoryEmojiItem("☝️", StoryEmojiCategory.GESTURES, "index up fact факт внимание"),
    StoryEmojiItem("👋", StoryEmojiCategory.GESTURES, "wave hello bye привет пока"),
    StoryEmojiItem("🤚", StoryEmojiCategory.GESTURES, "raised back hand стоп ладонь"),
    StoryEmojiItem("🖐️", StoryEmojiCategory.GESTURES, "hand five пять привет"),
    StoryEmojiItem("✋", StoryEmojiCategory.GESTURES, "stop high five стоп дай пять"),
    StoryEmojiItem("💪", StoryEmojiCategory.GESTURES, "muscle strong gym сила мощь спорт бицепс"),
    StoryEmojiItem("👊", StoryEmojiCategory.GESTURES, "fist bump бро кулак"),
    StoryEmojiItem("✊", StoryEmojiCategory.GESTURES, "raised fist power кулак сила"),
    StoryEmojiItem("🫡", StoryEmojiCategory.GESTURES, "salute respect честь уважение"),
    StoryEmojiItem("🤦", StoryEmojiCategory.GESTURES, "facepalm фейспалм рукалицо"),
    StoryEmojiItem("🤷", StoryEmojiCategory.GESTURES, "shrug idk dunno пожимаю плечами хз не знаю"),
    StoryEmojiItem("👀", StoryEmojiCategory.GESTURES, "eyes look watch глаза смотрю интересно"),
    StoryEmojiItem("🧠", StoryEmojiCategory.GESTURES, "brain smart iq мозг ум гений"),

    // VIBES
    StoryEmojiItem("🔥", StoryEmojiCategory.VIBES, "fire lit hot awesome огонь жара топ круто"),
    StoryEmojiItem("💯", StoryEmojiCategory.VIBES, "100 hundred perfect facts сто процентов база факт"),
    StoryEmojiItem("⚡", StoryEmojiCategory.VIBES, "lightning zap fast energy молния быстро энергия"),
    StoryEmojiItem("💥", StoryEmojiCategory.VIBES, "boom explosion bang взрыв бум мощно"),
    StoryEmojiItem("💫", StoryEmojiCategory.VIBES, "dizzy star magic звезда магия"),
    StoryEmojiItem("✨", StoryEmojiCategory.VIBES, "sparkles shine magic aesthetic блеск искра магия красиво"),
    StoryEmojiItem("🌟", StoryEmojiCategory.VIBES, "glowing star звезда супер"),
    StoryEmojiItem("⭐", StoryEmojiCategory.VIBES, "star favorite звезда топ"),
    StoryEmojiItem("🌈", StoryEmojiCategory.VIBES, "rainbow радуга"),
    StoryEmojiItem("☀️", StoryEmojiCategory.VIBES, "sun sunny summer солнце лето тепло"),
    StoryEmojiItem("🌙", StoryEmojiCategory.VIBES, "moon night луна ночь"),
    StoryEmojiItem("❄️", StoryEmojiCategory.VIBES, "snow ice winter снег лед зима холод"),
    StoryEmojiItem("💧", StoryEmojiCategory.VIBES, "drop water tear капля вода"),
    StoryEmojiItem("🌊", StoryEmojiCategory.VIBES, "wave ocean sea волна море океан"),
    StoryEmojiItem("💨", StoryEmojiCategory.VIBES, "dash wind fast ветер дым быстро"),
    StoryEmojiItem("💢", StoryEmojiCategory.VIBES, "anger comic злость"),
    StoryEmojiItem("💤", StoryEmojiCategory.VIBES, "zzz sleep скука сон"),
    StoryEmojiItem("💎", StoryEmojiCategory.VIBES, "gem diamond luxury алмаз бриллиант топ"),
    StoryEmojiItem("👑", StoryEmojiCategory.VIBES, "crown king queen legend корона король легенда"),
    StoryEmojiItem("🏆", StoryEmojiCategory.VIBES, "trophy winner champion кубок победа чемпион"),
    StoryEmojiItem("🥇", StoryEmojiCategory.VIBES, "gold medal first золото первый место"),
    StoryEmojiItem("🎯", StoryEmojiCategory.VIBES, "bullseye target exact цель точно в яблочко"),
    StoryEmojiItem("🚀", StoryEmojiCategory.VIBES, "rocket launch moon ракета погнали космос взлет"),
    StoryEmojiItem("🛸", StoryEmojiCategory.VIBES, "ufo alien нло космос"),

    // ANIMALS & NATURE
    StoryEmojiItem("🐱", StoryEmojiCategory.ANIMALS, "cat kitty meow кот кошка котик мяу"),
    StoryEmojiItem("🐶", StoryEmojiCategory.ANIMALS, "dog puppy woof собака пес щенок"),
    StoryEmojiItem("🦊", StoryEmojiCategory.ANIMALS, "fox лиса лис"),
    StoryEmojiItem("🐺", StoryEmojiCategory.ANIMALS, "wolf волк ауф"),
    StoryEmojiItem("🦁", StoryEmojiCategory.ANIMALS, "lion king лев"),
    StoryEmojiItem("🐯", StoryEmojiCategory.ANIMALS, "tiger тигр"),
    StoryEmojiItem("🐻", StoryEmojiCategory.ANIMALS, "bear медведь мишка"),
    StoryEmojiItem("🐼", StoryEmojiCategory.ANIMALS, "panda панда"),
    StoryEmojiItem("🐨", StoryEmojiCategory.ANIMALS, "koala коала"),
    StoryEmojiItem("🐸", StoryEmojiCategory.ANIMALS, "frog pepe жаба лягушка пепе"),
    StoryEmojiItem("🐵", StoryEmojiCategory.ANIMALS, "monkey обезьяна"),
    StoryEmojiItem("🙈", StoryEmojiCategory.ANIMALS, "see no evil shy не вижу стыдно ой"),
    StoryEmojiItem("🙉", StoryEmojiCategory.ANIMALS, "hear no evil не слышу"),
    StoryEmojiItem("🙊", StoryEmojiCategory.ANIMALS, "speak no evil oops молчу ой"),
    StoryEmojiItem("🦄", StoryEmojiCategory.ANIMALS, "unicorn magic единорог"),
    StoryEmojiItem("🦅", StoryEmojiCategory.ANIMALS, "eagle орел свобода"),
    StoryEmojiItem("🦆", StoryEmojiCategory.ANIMALS, "duck утка кря"),
    StoryEmojiItem("🦉", StoryEmojiCategory.ANIMALS, "owl night сова ночь"),
    StoryEmojiItem("🦋", StoryEmojiCategory.ANIMALS, "butterfly бабочка красиво"),
    StoryEmojiItem("🐝", StoryEmojiCategory.ANIMALS, "bee пчела"),
    StoryEmojiItem("🐍", StoryEmojiCategory.ANIMALS, "snake змея"),
    StoryEmojiItem("🦈", StoryEmojiCategory.ANIMALS, "shark акула"),
    StoryEmojiItem("🐉", StoryEmojiCategory.ANIMALS, "dragon дракон"),
    StoryEmojiItem("🌹", StoryEmojiCategory.ANIMALS, "rose flower love роза цветок"),
    StoryEmojiItem("🌸", StoryEmojiCategory.ANIMALS, "cherry blossom sakura сакура цветок весна"),
    StoryEmojiItem("🌻", StoryEmojiCategory.ANIMALS, "sunflower подсолнух"),
    StoryEmojiItem("🍀", StoryEmojiCategory.ANIMALS, "clover luck клевер удача"),
    StoryEmojiItem("🌵", StoryEmojiCategory.ANIMALS, "cactus кактус"),

    // FOOD
    StoryEmojiItem("🍕", StoryEmojiCategory.FOOD, "pizza пицца еда"),
    StoryEmojiItem("🍔", StoryEmojiCategory.FOOD, "burger бургер фастфуд"),
    StoryEmojiItem("🍟", StoryEmojiCategory.FOOD, "fries картошка фри"),
    StoryEmojiItem("🌭", StoryEmojiCategory.FOOD, "hotdog хотдог"),
    StoryEmojiItem("🌮", StoryEmojiCategory.FOOD, "taco тако"),
    StoryEmojiItem("🍣", StoryEmojiCategory.FOOD, "sushi суши роллы"),
    StoryEmojiItem("🍜", StoryEmojiCategory.FOOD, "ramen noodles рамен лапша"),
    StoryEmojiItem("🍩", StoryEmojiCategory.FOOD, "donut пончик сладкое"),
    StoryEmojiItem("🍪", StoryEmojiCategory.FOOD, "cookie печенье"),
    StoryEmojiItem("🎂", StoryEmojiCategory.FOOD, "cake birthday торт день рождения"),
    StoryEmojiItem("🍰", StoryEmojiCategory.FOOD, "shortcake dessert торт пирожное"),
    StoryEmojiItem("🍫", StoryEmojiCategory.FOOD, "chocolate шоколад"),
    StoryEmojiItem("🍿", StoryEmojiCategory.FOOD, "popcorn movie drama попкорн кино смотрю"),
    StoryEmojiItem("🍓", StoryEmojiCategory.FOOD, "strawberry клубника"),
    StoryEmojiItem("🍒", StoryEmojiCategory.FOOD, "cherry вишня"),
    StoryEmojiItem("🍑", StoryEmojiCategory.FOOD, "peach персик"),
    StoryEmojiItem("🍉", StoryEmojiCategory.FOOD, "watermelon арбуз лето"),
    StoryEmojiItem("🍋", StoryEmojiCategory.FOOD, "lemon лимон"),
    StoryEmojiItem("☕", StoryEmojiCategory.FOOD, "coffee morning кофе утро"),
    StoryEmojiItem("🍵", StoryEmojiCategory.FOOD, "tea matcha чай"),
    StoryEmojiItem("🧋", StoryEmojiCategory.FOOD, "boba bubble tea бабл ти"),
    StoryEmojiItem("🍺", StoryEmojiCategory.FOOD, "beer пиво"),
    StoryEmojiItem("🍻", StoryEmojiCategory.FOOD, "cheers beer чокаемся за встречу пиво"),
    StoryEmojiItem("🥂", StoryEmojiCategory.FOOD, "champagne cheers celebrate шампанское тост праздник"),
    StoryEmojiItem("🍷", StoryEmojiCategory.FOOD, "wine вино"),
    StoryEmojiItem("🍸", StoryEmojiCategory.FOOD, "cocktail коктейль"),

    // ACTIVITIES & OBJECTS
    StoryEmojiItem("🎉", StoryEmojiCategory.ACTIVITIES, "party popper congrats праздник поздравляю ура"),
    StoryEmojiItem("🎊", StoryEmojiCategory.ACTIVITIES, "confetti celebrate конфетти праздник"),
    StoryEmojiItem("🎈", StoryEmojiCategory.ACTIVITIES, "balloon шарик"),
    StoryEmojiItem("🎁", StoryEmojiCategory.ACTIVITIES, "gift present подарок"),
    StoryEmojiItem("🎵", StoryEmojiCategory.ACTIVITIES, "music note музыка трек"),
    StoryEmojiItem("🎶", StoryEmojiCategory.ACTIVITIES, "music song музыка песня вайб"),
    StoryEmojiItem("🎧", StoryEmojiCategory.ACTIVITIES, "headphones music наушники музыка"),
    StoryEmojiItem("🎤", StoryEmojiCategory.ACTIVITIES, "mic sing rap микрофон петь рэп"),
    StoryEmojiItem("🎸", StoryEmojiCategory.ACTIVITIES, "guitar rock гитара рок"),
    StoryEmojiItem("🎮", StoryEmojiCategory.ACTIVITIES, "game controller gaming игра геймпад играть"),
    StoryEmojiItem("🕹️", StoryEmojiCategory.ACTIVITIES, "joystick retro game джойстик игра"),
    StoryEmojiItem("🎲", StoryEmojiCategory.ACTIVITIES, "dice luck random кубик игра"),
    StoryEmojiItem("⚽", StoryEmojiCategory.ACTIVITIES, "football soccer футбол мяч"),
    StoryEmojiItem("🏀", StoryEmojiCategory.ACTIVITIES, "basketball баскетбол"),
    StoryEmojiItem("🥊", StoryEmojiCategory.ACTIVITIES, "boxing fight бокс драка"),
    StoryEmojiItem("🏋️", StoryEmojiCategory.ACTIVITIES, "gym workout зал тренировка"),
    StoryEmojiItem("📸", StoryEmojiCategory.ACTIVITIES, "camera photo flash камера фото кадр"),
    StoryEmojiItem("🎬", StoryEmojiCategory.ACTIVITIES, "movie cinema film кино фильм кадр"),
    StoryEmojiItem("💻", StoryEmojiCategory.ACTIVITIES, "laptop code work ноутбук код работа"),
    StoryEmojiItem("📱", StoryEmojiCategory.ACTIVITIES, "phone mobile телефон"),
    StoryEmojiItem("💸", StoryEmojiCategory.ACTIVITIES, "money wings rich деньги траты"),
    StoryEmojiItem("💰", StoryEmojiCategory.ACTIVITIES, "money bag cash деньги мешок"),
    StoryEmojiItem("🚗", StoryEmojiCategory.ACTIVITIES, "car drive машина авто"),
    StoryEmojiItem("✈️", StoryEmojiCategory.ACTIVITIES, "airplane travel flight самолет полет путешествие"),

    // SYMBOLS
    StoryEmojiItem("✅", StoryEmojiCategory.SYMBOLS, "check yes done ок готово да галочка"),
    StoryEmojiItem("❌", StoryEmojiCategory.SYMBOLS, "cross no wrong нет отмена крест"),
    StoryEmojiItem("❓", StoryEmojiCategory.SYMBOLS, "question what вопрос что"),
    StoryEmojiItem("❗", StoryEmojiCategory.SYMBOLS, "exclamation important важно внимание"),
    StoryEmojiItem("⁉️", StoryEmojiCategory.SYMBOLS, "interrobang wtf чтооо"),
    StoryEmojiItem("💬", StoryEmojiCategory.SYMBOLS, "speech chat message чат сообщение"),
    StoryEmojiItem("💭", StoryEmojiCategory.SYMBOLS, "thought bubble think мысль"),
    StoryEmojiItem("🔔", StoryEmojiCategory.SYMBOLS, "bell notification колокольчик уведомление"),
    StoryEmojiItem("🔒", StoryEmojiCategory.SYMBOLS, "lock private secure замок приватность"),
    StoryEmojiItem("🔑", StoryEmojiCategory.SYMBOLS, "key secret ключ"),
    StoryEmojiItem("📌", StoryEmojiCategory.SYMBOLS, "pin save закрепить"),
    StoryEmojiItem("🚩", StoryEmojiCategory.SYMBOLS, "red flag warning красный флаг редфлаг"),
    StoryEmojiItem("🏁", StoryEmojiCategory.SYMBOLS, "finish race финиш"),
    StoryEmojiItem("♾️", StoryEmojiCategory.SYMBOLS, "infinity forever бесконечность"),
    StoryEmojiItem("🔝", StoryEmojiCategory.SYMBOLS, "top best топ"),
    StoryEmojiItem("🆕", StoryEmojiCategory.SYMBOLS, "new новое"),
    StoryEmojiItem("🆘", StoryEmojiCategory.SYMBOLS, "sos help помощь"),
    StoryEmojiItem("🔞", StoryEmojiCategory.SYMBOLS, "18+ adult 18")
  )

  private val _recent = MutableStateFlow<List<String>>(loadRecent())
  val recent: StateFlow<List<String>> = _recent.asStateFlow()

  private fun recentFile(): File {
    val dir = File(getAppFilePath("temporary_content"))
    if (!dir.exists()) dir.mkdirs()
    return File(dir, "recent_story_emojis.txt")
  }

  private fun loadRecent(): List<String> {
    return try {
      val f = recentFile()
      if (!f.exists()) return quickDefaults
      val list = f.readLines().map { it.trim() }.filter { it.isNotEmpty() }
      if (list.isEmpty()) quickDefaults else list
    } catch (_: Throwable) {
      quickDefaults
    }
  }

  fun recordRecent(emoji: String) {
    val clean = emoji.trim()
    if (clean.isEmpty() || clean.contains("|") || clean.contains("]")) return
    val updated = buildList {
      add(clean)
      _recent.value.forEach { if (it != clean) add(it) }
    }.take(24)
    _recent.value = updated
    try {
      recentFile().writeText(updated.joinToString("\n"))
    } catch (_: Throwable) {
    }
  }

  fun search(query: String): List<StoryEmojiItem> {
    val q = query.trim().lowercase()
    if (q.isEmpty()) return all
    val tokens = q.split(" ").filter { it.isNotEmpty() }
    return all.filter { item ->
      tokens.all { token ->
        item.emoji.contains(token) ||
          item.keywords.contains(token, ignoreCase = true) ||
          item.category.label.contains(token, ignoreCase = true)
      }
    }
  }
}

@Composable
fun StoryReactionEmojiPickerOverlay(
  visible: Boolean,
  selectedEmojis: Set<String>,
  onEmojiSelected: (String) -> Unit,
  onDismiss: () -> Unit
) {
  if (appPlatform.isAndroid && visible) {
    BackHandler(onBack = onDismiss)
  }

  AnimatedVisibility(
    visible = visible,
    enter = fadeIn(tween(180)) + slideInVertically(
      animationSpec = spring(dampingRatio = 0.84f, stiffness = 380f)
    ) { it / 3 },
    exit = fadeOut(tween(150)) + slideOutVertically(tween(150)) { it / 3 },
    modifier = Modifier.fillMaxSize()
  ) {
    val primary = MaterialTheme.colors.primary
    val onSurface = MaterialTheme.colors.onSurface
    val isLight = MaterialTheme.colors.isLight
    val ultraMode = LiquidCapsuleConfig.ultraModeState.value

    var searchQuery by remember { mutableStateOf("") }
    var selectedCategory by remember { mutableStateOf<StoryEmojiCategory?>(null) } // null = All
    val recentEmojis by StoryEmojiCatalog.recent.collectAsState()

    val displayedEmojis = remember(searchQuery, selectedCategory, recentEmojis) {
      val trimmed = searchQuery.trim()
      if (trimmed.isNotEmpty()) {
        StoryEmojiCatalog.search(trimmed).map { it.emoji }.distinct()
      } else {
        when (selectedCategory) {
          null -> (recentEmojis + StoryEmojiCatalog.all.map { it.emoji }).distinct()
          StoryEmojiCategory.RECENT -> recentEmojis
          else -> StoryEmojiCatalog.all.filter { it.category == selectedCategory }.map { it.emoji }
        }
      }
    }

    val sheetShape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)
    val sheetTint = if (isLight) {
      lerp(Color(0xFFF3FAFF), primary, 0.08f).copy(alpha = if (ultraMode) 0.72f else 0.88f)
    } else {
      lerp(Color(0xFF0A131C), primary, 0.14f).copy(alpha = if (ultraMode) 0.72f else 0.88f)
    }
    val glassBlur = if (ultraMode) 4.2.dp else 6.8.dp

    Box(
      modifier = Modifier
        .fillMaxSize()
        .background(Color.Black.copy(alpha = 0.44f))
        .clickable(
          interactionSource = remember { MutableInteractionSource() },
          indication = null,
          onClick = onDismiss
        )
        .imePadding(),
      contentAlignment = Alignment.BottomCenter
    ) {
      Box(
        modifier = Modifier
          .fillMaxWidth()
          .shadow(elevation = 20.dp, shape = sheetShape, clip = false)
          .clickable(
            interactionSource = remember { MutableInteractionSource() },
            indication = null,
            onClick = {}
          )
      ) {
        LiquidGlassSurface(
          modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 320.dp, max = 460.dp),
          shape = sheetShape,
          cornerRadius = 28.dp,
          blurRadius = glassBlur,
          tintColor = sheetTint
        ) {
          Column(
            modifier = Modifier
              .fillMaxWidth()
              .navigationBarsPadding()
              .padding(top = 10.dp, bottom = 10.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
          ) {
            // Индикатор шторки
            Box(
              modifier = Modifier
                .align(Alignment.CenterHorizontally)
                .width(38.dp)
                .height(4.dp)
                .clip(CircleShape)
                .background(onSurface.copy(alpha = 0.24f))
            )

            // Поле поиска эмодзи (RU + EN)
            Row(
              modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp),
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
              Row(
                modifier = Modifier
                  .weight(1f)
                  .height(42.dp)
                  .clip(CircleShape)
                  .background(onSurface.copy(alpha = if (isLight) 0.08f else 0.11f))
                  .border(0.75.dp, onSurface.copy(alpha = 0.14f), CircleShape)
                  .padding(horizontal = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
              ) {
                Icon(
                  imageVector = Icons.Default.Search,
                  contentDescription = "Search emoji",
                  tint = onSurface.copy(alpha = 0.58f),
                  modifier = Modifier.size(19.dp)
                )
                Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                  if (searchQuery.isEmpty()) {
                    Text(
                      text = "Search emoji (fire, огонь, love...)",
                      color = onSurface.copy(alpha = 0.45f),
                      fontSize = 13.5.sp,
                      maxLines = 1
                    )
                  }
                  BasicTextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    singleLine = true,
                    textStyle = TextStyle(
                      color = onSurface,
                      fontSize = 14.sp
                    ),
                    cursorBrush = SolidColor(primary),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    modifier = Modifier.fillMaxWidth()
                  )
                }
                if (searchQuery.isNotEmpty()) {
                  IconButton(
                    onClick = {
                      RichHaptics.perform(HapticPattern.TICK)
                      searchQuery = ""
                    },
                    modifier = Modifier.size(26.dp)
                  ) {
                    Icon(
                      imageVector = Icons.Default.Close,
                      contentDescription = "Clear search",
                      tint = onSurface.copy(alpha = 0.60f),
                      modifier = Modifier.size(16.dp)
                    )
                  }
                }
              }

              IconButton(
                onClick = {
                  RichHaptics.perform(HapticPattern.CLICK)
                  onDismiss()
                },
                modifier = Modifier
                  .size(38.dp)
                  .clip(CircleShape)
                  .background(onSurface.copy(alpha = 0.08f))
              ) {
                Icon(
                  imageVector = Icons.Default.Close,
                  contentDescription = "Close",
                  tint = onSurface.copy(alpha = 0.78f),
                  modifier = Modifier.size(19.dp)
                )
              }
            }

            // Категории эмодзи (скрываются при активном поиске)
            if (searchQuery.isBlank()) {
              LazyRow(
                modifier = Modifier.fillMaxWidth(),
                contentPadding = PaddingValues(horizontal = 14.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
              ) {
                item(key = "cat_all") {
                  val isSel = selectedCategory == null
                  val inter = remember { MutableInteractionSource() }
                  Box(
                    modifier = Modifier
                      .expressivePress(inter, targetScale = 0.92f)
                      .clip(CircleShape)
                      .background(if (isSel) primary.copy(alpha = 0.88f) else onSurface.copy(alpha = 0.08f))
                      .clickable(interactionSource = inter, indication = null) {
                        RichHaptics.perform(HapticPattern.SELECTION_CHANGE)
                        selectedCategory = null
                      }
                      .padding(horizontal = 12.dp, vertical = 6.dp),
                    contentAlignment = Alignment.Center
                  ) {
                    Text(
                      text = "All",
                      color = if (isSel) MaterialTheme.colors.onPrimary else onSurface.copy(alpha = 0.82f),
                      fontSize = 12.sp,
                      fontWeight = if (isSel) FontWeight.Bold else FontWeight.Medium
                    )
                  }
                }

                items(StoryEmojiCategory.values().toList(), key = { it.name }) { cat ->
                  val isSel = selectedCategory == cat
                  val inter = remember { MutableInteractionSource() }
                  Row(
                    modifier = Modifier
                      .expressivePress(inter, targetScale = 0.92f)
                      .clip(CircleShape)
                      .background(if (isSel) primary.copy(alpha = 0.88f) else onSurface.copy(alpha = 0.08f))
                      .clickable(interactionSource = inter, indication = null) {
                        RichHaptics.perform(HapticPattern.SELECTION_CHANGE)
                        selectedCategory = cat
                      }
                      .padding(horizontal = 10.dp, vertical = 5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                  ) {
                    Text(text = cat.icon, fontSize = 14.sp)
                    if (isSel) {
                      Text(
                        text = cat.label,
                        color = MaterialTheme.colors.onPrimary,
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.Bold
                      )
                    }
                  }
                }
              }
            }

            // Сетка эмодзи
            if (displayedEmojis.isEmpty()) {
              Box(
                modifier = Modifier
                  .weight(1f)
                  .fillMaxWidth()
                  .padding(horizontal = 24.dp),
                contentAlignment = Alignment.Center
              ) {
                Text(
                  text = "No emojis found for \"$searchQuery\"",
                  color = onSurface.copy(alpha = 0.56f),
                  fontSize = 13.5.sp,
                  textAlign = TextAlign.Center
                )
              }
            } else {
              LazyVerticalGrid(
                columns = GridCells.Adaptive(minSize = 48.dp),
                modifier = Modifier
                  .weight(1f)
                  .fillMaxWidth(),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
              ) {
                items(displayedEmojis, key = { it }) { emoji ->
                  val isSelected = emoji in selectedEmojis
                  val emojiInter = remember { MutableInteractionSource() }
                  Box(
                    modifier = Modifier
                      .size(48.dp)
                      .expressivePress(emojiInter, targetScale = 0.84f)
                      .clip(CircleShape)
                      .background(
                        if (isSelected) primary.copy(alpha = if (isLight) 0.22f else 0.34f)
                        else Color.Transparent
                      )
                      .then(
                        if (isSelected) {
                          Modifier.border(1.2.dp, primary.copy(alpha = 0.78f), CircleShape)
                        } else {
                          Modifier
                        }
                      )
                      .clickable(interactionSource = emojiInter, indication = null) {
                        RichHaptics.perform(HapticPattern.SELECTION_CHANGE)
                        StoryEmojiCatalog.recordRecent(emoji)
                        onEmojiSelected(emoji)
                        onDismiss()
                      },
                    contentAlignment = Alignment.Center
                  ) {
                    Text(
                      text = emoji,
                      fontSize = 26.sp,
                      textAlign = TextAlign.Center
                    )
                  }
                }
              }
            }
          }
        }
      }
    }
  }
}
