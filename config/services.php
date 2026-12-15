<?php

return [

    /*
    |--------------------------------------------------------------------------
    | Third Party Services
    |--------------------------------------------------------------------------
    |
    | This file is for storing the credentials for third party services such
    | as Mailgun, Postmark, AWS and more. This file provides the de facto
    | location for this type of information, allowing packages to have
    | a conventional file to locate the various service credentials.
    |
    */

    'postmark' => [
        'key' => env('POSTMARK_API_KEY'),
    ],

    'resend' => [
        'key' => env('RESEND_API_KEY'),
    ],

    'ses' => [
        'key' => env('AWS_ACCESS_KEY_ID'),
        'secret' => env('AWS_SECRET_ACCESS_KEY'),
        'region' => env('AWS_DEFAULT_REGION', 'us-east-1'),
    ],

    'google_oauth' => [
        'client_id' => env('GOOGLE_OAUTH_CLIENT_ID'),
        'client_secret' => env('GOOGLE_OAUTH_CLIENT_SECRET'),
        'redirect_uri' => env('GOOGLE_OAUTH_REDIRECT_URI'),
    ],

    'microsoft_oauth' => [
        'client_id' => env('MICROSOFT_OAUTH_CLIENT_ID'),
        'client_secret' => env('MICROSOFT_OAUTH_CLIENT_SECRET'),
        'tenant_id' => env('MICROSOFT_OAUTH_TENANT_ID', 'common'),
        'redirect_uri' => env('MICROSOFT_OAUTH_REDIRECT_URI'),
    ],

    'slack' => [
        'notifications' => [
            'bot_user_oauth_token' => env('SLACK_BOT_USER_OAUTH_TOKEN'),
            'channel' => env('SLACK_BOT_USER_DEFAULT_CHANNEL'),
        ],
    ],

    'gemini' => [
        'api_key' => env('GEMINI_API_KEY'),
        'model' => env('GEMINI_MODEL', 'gemini-3.5-flash'),
    ],

    'paypal' => [
        'mode' => env('PAYPAL_MODE', 'live'),
        'client_id' => env('PAYPAL_CLIENT_ID'),
        'client_secret' => env('PAYPAL_CLIENT_SECRET'),
        'account_id' => env('PAYPAL_BSOLUTIONS_ACCOUNT_ID'),
        'user_id' => (int) env('PAYPAL_USER_ID', 1),
    ],

    'divisa' => [
        'api_key' => env('DIVISA_API_KEY'),
        'base_url' => env('DIVISA_API_BASE_URL', 'https://api.divisa.do'),
        'cache_ttl_seconds' => (int) env('DIVISA_CACHE_TTL_SECONDS', 3600),
    ],

];
