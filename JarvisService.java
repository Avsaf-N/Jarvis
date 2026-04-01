package com.jarvis.app.service;

import android.app.Service;
import android.content.Intent;
import android.os.Build;
import android.os.IBinder;
import android.util.Log;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;

import com.jarvis.app.bridge.PlatformBridge;
import com.jarvis.app.executors.CallExecutor;
import com.jarvis.app.executors.MessageExecutor;
import com.jarvis.app.service.commands.CommandMatcher;
import com.jarvis.app.service.commands.CommandParser;
import com.jarvis.app.service.commands.CommandRegistry;
import com.jarvis.app.service.commands.CommandResponse;
import com.jarvis.app.service.commands.ExecutorRouter;
import com.jarvis.app.service.voice.SpeechExecutor;
import com.jarvis.app.utils.STTFilter;

import java.util.List;

public class JarvisService extends Service {

    private android.speech.tts.TextToSpeech textToSpeech;
    private JarvisState currentState=JarvisState.SLEEP;
    private NotificationController notificationController;
    private OverlayManager overlayManager;
    private SpeechExecutor speechExecutor;
    private java.util.List<com.jarvis.app.models.SelectionOption> pendingSelection;
    //private List<ContactOption> pendingSelection=null;
    //private List<SelectionOption> pendingSelection;
    private String pendingCallNumber=null;
    private String pendingCallName=null;
    private android.os.Handler selectionHandler=new android.os.Handler();
    private Runnable selectionTimeoutRunnable;
    private PlatformBridge platformBridge;
    private String lastCommandText = "";
    private String lastSpeechText = "";
    private String lastAIQuery = null;
    private String lastAIResponse = null;
    private boolean isControlMode = false;
    public String pendingMessageContact;
    public String pendingMessageText;
    private String pendingMessageApp;
    private static class ContactOption{
        String name;
        String number;
        ContactOption(String name,String number){
            this.name=name;
            this.number=number;
        }
    }
    private static JarvisService instance;
    public static JarvisService getInstance(){
        return instance;
    }

    @Override
    public void onCreate(){
        super.onCreate();

        CommandRegistry.load(this);
        notificationController=new NotificationController(this);
        instance = this;
        startForeground(
                notificationController.getNotificationId(),
                notificationController.buildSleepNotification()
        );

        overlayManager=new OverlayManager(this);

        initSpeechExecutor();
        initTTS();
        if(android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M){
            if(!android.provider.Settings.canDrawOverlays(this)){
                speak("Overlay permission is required for Jarvis interface");
            }
        }

    }

    public void reloadCommands(){
        CommandRegistry.reload(this);
        speak("Commands updated");
    }

    private void initSpeechExecutor(){

        speechExecutor=new SpeechExecutor(this,new SpeechExecutor.Events(){

            @Override
            public void onPartial(String partial){
                if(partial==null||partial.isEmpty())return;
                Log.d("JARVIS_DEBUG","SERVICE_PARTIAL: "+partial);
                overlayManager.updateText(partial);
            }

            @RequiresApi(api = Build.VERSION_CODES.P)
            @Override
            public void onFinal(String finalText){
                overlayManager.updateText(finalText);
                handleFinalCommand(finalText);
            }

            @Override
            public void onStatus(String status){
                if("LISTENING".equals(status)){
                    if(currentState!=JarvisState.SELECTION){
                        updateState(JarvisState.LISTENING);
                    }
                }
                //else{if(currentState!=JarvisState.SELECTION){updateState(JarvisState.SLEEP);}}
            }

            @Override
            public void onError(String error){
                if("mic_permission_missing".equals(error)){
                    speak("Microphone permission is required");
                    return;
                }
                Log.d("JarvisService","Speech error:"+error);
                updateState(JarvisState.SLEEP);
            }
        });
    }

    /*
    private void handleCall(String rawText){
        String target=rawText.toLowerCase().replace("call","").trim();
        List<String[]> matches=CallExecutor.findMatchingContacts(this,target);
        if(matches.size()==0){
            speak("No contact found");
        }
        else if(matches.size()==1){
            String number=matches.get(0)[1];
            String name=matches.get(0)[0];
            pendingCallNumber=number;
            pendingCallName=name;
            speak("Call "+name+"? Yes or no.");
        }
        else{
            pendingSelection = new java.util.ArrayList<>();
            StringBuilder listText = new StringBuilder();
            for(int i = 0; i < matches.size(); i++){
                String name = matches.get(i)[0];
                String number = matches.get(i)[1];
                pendingSelection.add(
                        new com.jarvis.app.models.SelectionOption(name, number)
                );
                listText.append(i + 1)
                        .append(". ")
                        .append(name)
                        .append("\n");
            }
            startSelectionTimeout();
            overlayManager.updateText(listText.toString());
            speak("I found multiple contacts. Say a number",false);
        }
    }
     */

    private void initTTS(){

        textToSpeech=new android.speech.tts.TextToSpeech(this,status->{
            if(status==android.speech.tts.TextToSpeech.SUCCESS){
                textToSpeech.setLanguage(java.util.Locale.getDefault());
            }
        });

        textToSpeech.setOnUtteranceProgressListener(new android.speech.tts.UtteranceProgressListener(){

            @Override
            public void onStart(String utteranceId){}

            @Override
            public void onDone(String utteranceId){

                new android.os.Handler(getMainLooper()).post(()->{

                    Intent intent = new Intent("JARVIS_LISTENING");
                    intent.setPackage(getPackageName());
                    sendBroadcast(intent);

                    if(pendingSelection==null && pendingCallNumber==null){
                        overlayManager.removeOverlay();
                    }

                    if(speechExecutor!=null){
                        speechExecutor.startListening();
                    }

                    updateState(JarvisState.LISTENING);
                });
            }

            @Override
            public void onError(String utteranceId){}
        });
    }

    private void speak(String text){
        speak(text,true);
    }

    private void speak(String text,boolean overrideOverlay){
        lastSpeechText = text;
        if(speechExecutor!=null){
            speechExecutor.destroy();
        }

        updateState(JarvisState.SPEAKING);

        Intent intent = new Intent("JARVIS_SPEAKING");
        intent.setPackage(getPackageName());
        sendBroadcast(intent);

        if(overrideOverlay){
            overlayManager.updateText(text);
        }

        textToSpeech.speak(
                text,
                android.speech.tts.TextToSpeech.QUEUE_FLUSH,
                null,
                "JARVIS_TTS"
        );
    }

    @RequiresApi(api = Build.VERSION_CODES.P)
    private void handleFinalCommand(String text){
        String lower = text.toLowerCase();
        if(text.contains("control mode")){
            isControlMode = true;
            speak("Control mode activated");
            return;
        }
        if(text.contains("normal mode")){
            isControlMode = false;
            speak("Normal mode activated");
            return;
        }
        if(lower.contains("switch to gemini")|| lower.contains("use gemini")){
            com.jarvis.app.ai.AIClient.setMode(
                    com.jarvis.app.ai.AIClient.AiMode.GEMINI
            );
            speak("Switched to Gemini");
            return;
        }
        if(lower.contains("switch to open router") || lower.contains("use open router")){
            com.jarvis.app.ai.AIClient.setMode(
                    com.jarvis.app.ai.AIClient.AiMode.OPENROUTER
            );
            speak("Switched to Open Router");
            return;
        }
        if(lower.contains("current model") || lower.contains("which model")){
            String mode = com.jarvis.app.ai.AIClient.getCurrentMode();
            if(mode.equals("gemini")){
                speak("Current model is Gemini");
            }else if(mode.equals("openrouter")){
                speak("Current model is Open Router");
            }else{
                speak("Model not set");
            }
            return;
        }

        text = STTFilter.correct(text);
        text = CommandParser.clean(text);
        String t = com.jarvis.app.utils.STTNormalizer.normalize(text);
        //  MESSAGE TEXT MODE (VERY IMPORTANT)
        if(pendingMessageApp != null && pendingMessageContact != null &&
                (pendingMessageText == null || pendingMessageText.isEmpty())){
            pendingMessageText = text;
            speak("Sending message to " + pendingMessageContact + " on " + pendingMessageApp);
            MessageExecutor.sendMessage(
                    this,
                    pendingMessageContact,
                    pendingMessageText,
                    pendingMessageApp
            );
            new android.os.Handler().postDelayed(() -> {
                com.jarvis.app.executors.TouchExecutor.clickSendButton();
            },2000);

            new android.os.Handler().postDelayed(() -> {
                pendingMessageContact=null;
                pendingMessageText=null;
                pendingMessageApp=null;
            },2200);


            //speak("Opening " + pendingMessageApp);
            return;
        }
        CommandMatcher.MatchResult result = CommandMatcher.match(text);
        if(!text.equals("again") && !text.equals("speak again")){
            lastCommandText = text;
        }
        // ---------- selection ----------
        if(pendingSelection!=null){
            if(isNo(t)){
                pendingSelection=null;
                selectionHandler.removeCallbacks(selectionTimeoutRunnable);
                speak("okay Cancelled");
                overlayManager.removeOverlay();
                return;
            }
            int number=normalizeNumber(t);
            if(number > 0 && number <= pendingSelection.size()){
                com.jarvis.app.models.SelectionOption option =
                        pendingSelection.get(number - 1);
                pendingSelection = null;
                selectionHandler.removeCallbacks(selectionTimeoutRunnable);
                //  APP SELECTION
                if(option.data instanceof Integer){
                    int app = (int) option.data;
                    if(app == 1){
                        pendingMessageApp = "whatsapp";
                    }else if(app == 2){
                        pendingMessageApp = "sms";
                    }
                    if(pendingMessageText == null || pendingMessageText.isEmpty()){
                        speak("What should I send?");
                    }else{
                        speak("Sending message to " + pendingMessageContact + " on " + pendingMessageApp);
                        pendingMessageApp = null;
                        pendingMessageContact = null;
                        pendingMessageText = null;
                    }
                    return;
                }

                //  CALL
                if(option.data instanceof String){
                    String phone = (String) option.data;
                    String name = option.label;
                    pendingCallNumber = phone;
                    pendingCallName = name;
                    overlayManager.updateText("Call " + name + " ?");
                    speak("Call " + name + "?");
                    return;
                }
            }
            StringBuilder listText=new StringBuilder();
            for(int i=0;i<pendingSelection.size();i++){
                listText.append(i+1).append(". ").append(pendingSelection.get(i).label).append("\n");
            }
            overlayManager.updateText(listText.toString());
            speak("Invalid selection. Say a valid number or cancel.",false);
            return;
        }

        // ---------- call confirmation ----------
        if(pendingCallNumber!=null){
            if(isYes(t)){
                String name = pendingCallName;
                String phone=pendingCallNumber;
                overlayManager.updateText("Calling "+name);
                speak("Calling now");
                new android.os.Handler().postDelayed(() -> {
                    CallExecutor.callNumber(JarvisService.this,phone);
                    pendingCallNumber=null;
                    pendingCallName=null;
                },1200);
                return;
            }
            if(isNo(t)){
                pendingCallNumber=null;
                pendingCallName=null;
                speak("Okay Cancelled");
                return;
            }
            speak("Say yes or no");
            return;
        }
        updateState(JarvisState.PROCESSING);
        if(result == null){
            if(isCommandLike(t)){
                speak("I didn't understand, say again");
            }else{
                if(isControlMode){
                    speak("Control mode is on. Only commands are allowed.");
                }else{
                    handleAIQuery(text);
                    return;
                    //speak("ai call"); //temporary changed till testing
                }
            }
            return;
        }
        CommandResponse response = ExecutorRouter.execute(
                this,
                result.getCommand(),
                result.getParams()
        );
        if(response != null){
            String msg = response.getMessage();
            if(msg != null && !msg.isEmpty()){
                speak(msg);
            }
        }else{
            speak("Execution failed");
        }
    }
    //handleAIQuery(text);


    public void startGenericSelection(java.util.List<com.jarvis.app.models.SelectionOption> list, String speakText){
        pendingSelection = list;
        startSelectionTimeout();
        StringBuilder listText = new StringBuilder();
        for(int i = 0; i < list.size(); i++){
            listText.append(i + 1)
                    .append(". ")
                    .append(list.get(i).label)
                    .append("\n");
        }
        overlayManager.updateText(listText.toString());
        speak(speakText, false);
    }

    private boolean isCommandLike(String text){
        text = text.toLowerCase();
        return text.startsWith("open") ||
                text.startsWith("call") ||
                text.startsWith("message") ||
                text.startsWith("send") ||
                text.startsWith("set") ||
                text.startsWith("turn") ||
                text.startsWith("increase") ||
                text.startsWith("decrease") ||
                text.startsWith("go") ||
                text.startsWith("play") ||
                text.startsWith("pause") ||
                text.startsWith("search") ||
                text.startsWith("type") ||
                text.startsWith("swipe") ||
                text.startsWith("tap");
    }

    private void handleAIQuery(String text){
        updateState(JarvisState.THINKING);
        String finalQuery;
        // 🔥 simple context handling
        if(isFollowUp(text)){
            finalQuery = lastAIQuery + " " + text;
        }else{
            finalQuery = text;
        }
        com.jarvis.app.ai.AIClient.ask(finalQuery, new com.jarvis.app.ai.AIClient.Callback() {
            @Override
            public void onResponse(String response) {
                lastAIQuery = finalQuery;
                lastAIResponse = response;
                new android.os.Handler(getMainLooper()).post(() -> {
                    speak(response);
                });
            }
            @Override
            public void onError(String error) {
                new android.os.Handler(getMainLooper()).post(() -> {
                    speak("Something went wrong");
                });
            }
        });
    }

    private boolean isFollowUp(String text){
        text = text.toLowerCase();
        return text.startsWith("he") ||
                text.startsWith("she") ||
                text.startsWith("it") ||
                text.startsWith("they") ||
                text.startsWith("his") ||
                text.startsWith("her") ||
                text.startsWith("its") ||
                text.startsWith("their") ||
                text.contains("that") ||
                text.contains("this");
    }

    private boolean isYes(String t){
        return t.contains("yes")
                || t.contains("haan")
                || t.contains("ha")
                || t.contains("ok")
                || t.contains("call")
                || t.contains("yas")
                || t.contains("yash")
                || t.contains("do it");
    }

    private boolean isNo(String t){
        return t.contains("no")
                || t.contains("cancel")
                || t.contains("stop")
                || t.contains("nahi")
                || t.contains("terminate")
                || t.contains("abort")
                || t.contains("exit")
                || t.contains("back")
                || t.contains("na");
    }

    private int normalizeNumber(String text){

        text = text.toLowerCase().trim();

        String[] tokens = text.split("\\s+");

        String last = tokens[tokens.length - 1];

        // numeric
        try{
            return Integer.parseInt(last);
        }catch(Exception ignored){}

        switch(last){

            case "one":
            case "won":
            case "van":
                return 1;

            case "two":
            case "too":
            case "tu":
                return 2;

            case "three":
            case "tree":
                return 3;

            case "four":
                return 4;

            case "five":
                return 5;

            case "six":
                return 6;

            case "seven":
                return 7;

            case "eight":
            case "ate":
                return 8;

            case "nine":
                return 9;

            case "ten":
                return 10;
        }

        return -1;
    }

    private void startSelectionTimeout(){

        if(selectionTimeoutRunnable!=null){
            selectionHandler.removeCallbacks(selectionTimeoutRunnable);
        }

        selectionTimeoutRunnable=()->{

            if(pendingSelection!=null){
                pendingSelection=null;
                speak("Time up. Command cancelled.");
            }
        };

        selectionHandler.postDelayed(selectionTimeoutRunnable,30000);
    }

    private void startListening(){
        if(currentState == JarvisState.LISTENING){
            return;
        }
        if(speechExecutor!=null){
            speechExecutor.startListening();
            updateState(JarvisState.LISTENING);
            // UI ko batane ke liye broadcast
            Intent intent = new Intent("JARVIS_LISTENING");
            intent.setPackage(getPackageName());
            sendBroadcast(intent);
        }
    }

    public void stopListening(){
        overlayManager.removeOverlay();
        if(speechExecutor!=null){
            speechExecutor.destroy();
        }
        updateState(JarvisState.SLEEP);
        // UI ko batane ke liye broadcast
        Intent intent = new Intent("JARVIS_SLEEP");
        intent.setPackage(getPackageName());
        sendBroadcast(intent);
    }

    public void voicestopListening(){
        speak("Okay");
        new android.os.Handler().postDelayed(() -> {
            overlayManager.removeOverlay();
            if(speechExecutor!=null){
                speechExecutor.destroy();
            }
            updateState(JarvisState.SLEEP);
            // UI ko batane ke liye broadcast
            Intent intent = new Intent("JARVIS_SLEEP");
            intent.setPackage(getPackageName());
            sendBroadcast(intent);
        },1200);
    }

    @Override
    public int onStartCommand(Intent intent,int flags,int startId){

        startForeground(
                notificationController.getNotificationId(),
                notificationController.buildSleepNotification()
        );

        if(intent!=null&&intent.getAction()!=null){

            switch(intent.getAction()){

                case "ACTION_START":
                    startListening();
                    break;

                case "ACTION_STOP":
                    stopListening();
                    break;
            }
        }

        return START_STICKY;
    }

    @Nullable
    @Override
    public IBinder onBind(Intent intent){
        return null;
    }

    @Override
    public void onDestroy(){

        if(textToSpeech!=null){
            textToSpeech.shutdown();
        }

        stopForeground(true);

        super.onDestroy();
    }

    private void updateState(JarvisState newState){

        currentState=newState;

        switch(newState){

            case SLEEP:
                notificationController.update(
                        notificationController.buildSleepNotification()
                );
                break;

            case LISTENING:
                notificationController.update(
                        notificationController.buildListeningNotification()
                );
                break;

            case PROCESSING:
                overlayManager.updateText("Processing...");
                break;

            case SEARCHING:
                overlayManager.updateText("Searching...");
                break;

            case THINKING:
                overlayManager.updateText("Thinking...");
                break;

            case SPEAKING:
                break;

            case SELECTION:
                break;
        }
    }

    public String getCurrentState(){
        return currentState.name();
    }

    @RequiresApi(api = Build.VERSION_CODES.P)
    public void repeatLastCommand(){
        if(lastCommandText == null || lastCommandText.isEmpty()){
            speak("No command to repeat");
            return;
        }

        handleFinalCommand(lastCommandText);
    }

    public void repeatLastSpeech(){

        if(lastSpeechText == null || lastSpeechText.isEmpty()){
            return;
        }
        speak(lastSpeechText);
    }



}